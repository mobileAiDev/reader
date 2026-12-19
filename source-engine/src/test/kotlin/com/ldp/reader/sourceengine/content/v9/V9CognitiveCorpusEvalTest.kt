package com.ldp.reader.sourceengine.content.v9

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkResult
import com.ldp.reader.sourceengine.content.v8.V8ChapterMarkState
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityGate
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdict
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerifier
import com.ldp.reader.sourceengine.content.v8.V8SalientNgramProfile
import com.ldp.reader.sourceengine.content.v8.V8SourceRunRequest
import com.ldp.reader.sourceengine.content.v8.V8TailBoundarySearchSession
import com.ldp.reader.sourceengine.content.v8.V8TailBoundarySelector
import com.ldp.reader.sourceengine.content.v8.V8ValidationChapter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.random.Random
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * CPU-only blind JVM evaluation harness for V9 NovelGuard ONNX + cognitive validator + surgical stitching.
 *
 * Gated by `V9_RUN_EVAL=1` so normal `:source-engine:test` skips cleanly.
 * Supported `V9_EVAL_TARGET` values: `holdout100`, `widespan40`, `livepirate`, `dev200`, `multigenre`, `all` (default).
 * Optional overrides: `V9_MODEL_DIR`, `V9_BGE_CORPUS_DIR`, `V9_LIVE_CORPUS_DIR`, `V9_EVAL_OUT`, `V9_EVAL_THREADS`.
 */
class V9CognitiveCorpusEvalTest {

    private val gson: Gson = GsonBuilder().setPrettyPrinting().serializeNulls().create()
    private val chapterNormalizer = ChapterNormalizer()
    private val qualityGate = V8ChapterQualityGate()

    @Test
    fun evaluatesHoldout100Corpus() {
        val (explicitTarget, _) = requireSuiteEnabled(SUITE_HOLDOUT_100)
        val corpusFile = File(resolveBgeCorpusDir(), "corpus_holdout_100.json")
        check(corpusFile.isFile) { "Missing Holdout-100 corpus file: ${corpusFile.absolutePath}" }
        val (modelDir, model) = openConfiguredModel()
        model.use { guardModel ->
            val report = evaluateSequenceCorpus(
                suiteName = SUITE_HOLDOUT_100,
                corpusFile = corpusFile,
                model = guardModel,
                minRequiredBooks = 50,
                explicitTarget = explicitTarget
            )
            mergeAndWriteSuiteReport(SUITE_HOLDOUT_100, modelDir, guardModel.thresholds, report)
        }
    }

    @Test
    fun evaluatesWideSpan40Corpus() {
        requireSuiteEnabled(SUITE_WIDESPAN_40)
        val corpusFile = File(resolveBgeCorpusDir(), "corpus_widespan_40.json")
        check(corpusFile.isFile) { "Missing WideSpan-40 corpus file: ${corpusFile.absolutePath}" }
        val (modelDir, model) = openConfiguredModel()
        model.use { guardModel ->
            val report = evaluateWideSpan40(corpusFile, guardModel)
            mergeAndWriteSuiteReport(SUITE_WIDESPAN_40, modelDir, guardModel.thresholds, report)
        }
    }

    @Test
    fun evaluatesLivePirateCorpus() {
        requireSuiteEnabled(SUITE_LIVE_PIRATE)
        val liveDir = resolveLiveCorpusDir()
        val kouwenFile = File(liveDir, "kouwen_real_full_tail.json")
        val samplesFile = File(liveDir, "real_pirate_samples.json")
        check(kouwenFile.isFile) { "Missing Kouwen tail corpus file: ${kouwenFile.absolutePath}" }
        check(samplesFile.isFile) { "Missing real pirate samples file: ${samplesFile.absolutePath}" }
        val (modelDir, model) = openConfiguredModel()
        model.use { guardModel ->
            val report = evaluateLivePirate(kouwenFile, samplesFile, guardModel)
            mergeAndWriteSuiteReport(SUITE_LIVE_PIRATE, modelDir, guardModel.thresholds, report)
        }
    }

    @Test
    fun evaluatesDev200Corpus() {
        val (explicitTarget, _) = requireSuiteEnabled(SUITE_DEV_200)
        val corpusFile = File(resolveBgeCorpusDir(), "corpus_200.json")
        if (!corpusFile.isFile) {
            check(!explicitTarget) { "Missing DEV-200 corpus file: ${corpusFile.absolutePath}" }
            assumeTrue("Skipping dev200: ${corpusFile.absolutePath} not found on disk", false)
        }
        val (modelDir, model) = openConfiguredModel()
        model.use { guardModel ->
            val report = evaluateSequenceCorpus(
                suiteName = SUITE_DEV_200,
                corpusFile = corpusFile,
                model = guardModel,
                minRequiredBooks = 150,
                explicitTarget = explicitTarget
            )
            mergeAndWriteSuiteReport(SUITE_DEV_200, modelDir, guardModel.thresholds, report)
        }
    }

    @Test
    fun evaluatesMultiGenreCorpus() {
        val (explicitTarget, _) = requireSuiteEnabled(SUITE_MULTIGENRE)
        val corpusFile = File(resolveBgeCorpusDir(), "corpus_multigenre.json")
        if (!corpusFile.isFile) {
            check(!explicitTarget) { "Missing MultiGenre-22 corpus file: ${corpusFile.absolutePath}" }
            assumeTrue("Skipping multigenre: ${corpusFile.absolutePath} not found on disk", false)
        }
        val (modelDir, model) = openConfiguredModel()
        model.use { guardModel ->
            val report = evaluateSequenceCorpus(
                suiteName = SUITE_MULTIGENRE,
                corpusFile = corpusFile,
                model = guardModel,
                minRequiredBooks = 10,
                explicitTarget = explicitTarget
            )
            mergeAndWriteSuiteReport(SUITE_MULTIGENRE, modelDir, guardModel.thresholds, report)
        }
    }

    @Test
    fun evaluatesBlind1000AndComplete150Corpus() {
        val (explicitTarget, _) = requireSuiteEnabled(SUITE_BLIND_1000)
        val envSpansPath = System.getenv("V9_EVAL_SPANS_PATH")?.trim()?.takeIf { it.isNotEmpty() }
        val envCompletePath = System.getenv("V9_EVAL_COMPLETE_PATH")?.trim()?.takeIf { it.isNotEmpty() }
        val blindDir = resolveBlindCorpusDir()
        val spansFile = if (envSpansPath != null) {
            File(envSpansPath)
        } else {
            val dedupSpansFile = File(blindDir, "corpus_blind_1000_spans_dedup.json")
            val rawSpansFile = File(blindDir, "corpus_blind_1000_spans.json")
            if (dedupSpansFile.isFile) dedupSpansFile else rawSpansFile
        }
        val completeFile = if (envCompletePath != null) {
            File(envCompletePath)
        } else {
            File(blindDir, "corpus_complete_150.jsonl")
        }

        if (!spansFile.isFile || !completeFile.isFile) {
            val missingMsg = "Missing blind1000/complete150 files under ${blindDir.absolutePath}: " +
                "spans=${spansFile.name}(${spansFile.isFile}), complete=${completeFile.name}(${completeFile.isFile})"
            check(!explicitTarget) { missingMsg }
            assumeTrue("Skipping blind1000: $missingMsg", false)
        }

        val modelDir = resolveConfiguredModelDir()
        val firstModel = openModelInDir(modelDir, threadsOverride = 2)
        val workerCount = (System.getenv("V9_EVAL_WORKERS")?.toIntOrNull()?.coerceIn(1, 6))
            ?: Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val workerModels = ArrayList<V9NovelGuardModel>(workerCount).apply {
            add(firstModel)
            repeat(workerCount - 1) {
                add(openModelInDir(modelDir, threadsOverride = 2))
            }
        }
        try {
            val report = evaluateBlind1000AndComplete150(
                spansFile = spansFile,
                completeFile = completeFile,
                workerModels = workerModels,
                explicitTarget = explicitTarget
            )
            mergeAndWriteSuiteReport(SUITE_BLIND_1000, modelDir, firstModel.thresholds, report)
        } finally {
            workerModels.forEach { m -> runCatching { m.close() } }
        }
    }

    private fun resolveConfiguredModelDir(): File {
        val envDir = System.getenv("V9_MODEL_DIR")?.trim()?.takeIf { it.isNotEmpty() }
        return if (envDir != null) {
            File(envDir).also { dir ->
                check(dir.isDirectory) { "V9_MODEL_DIR does not exist or is not a directory: ${dir.absolutePath}" }
            }
        } else {
            listOf(
                File("app/src/main/assets/novel-guard-v9-onnx"),
                File("../app/src/main/assets/novel-guard-v9-onnx")
            ).firstOrNull { it.isDirectory }
                ?: error(
                    "Missing bundled V9 ONNX directory under app/src/main/assets/novel-guard-v9-onnx " +
                        "or ../app/src/main/assets/novel-guard-v9-onnx (cwd=${File(".").absolutePath})"
                )
        }
    }

    private fun openModelInDir(modelDir: File, threadsOverride: Int? = null): V9NovelGuardModel {
        val modelFile = File(modelDir, "model_quantized.onnx")
        val vocabFile = File(modelDir, "vocab.txt")
        check(modelFile.isFile && modelFile.length() > 0L) {
            "Missing or empty V9 ONNX model at ${modelFile.absolutePath}"
        }
        check(vocabFile.isFile && vocabFile.length() > 0L) {
            "Missing or empty V9 vocab at ${vocabFile.absolutePath}"
        }
        val threads = threadsOverride
            ?: System.getenv("V9_EVAL_THREADS")?.toIntOrNull()?.coerceIn(1, 8)
            ?: Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        return V9NovelGuardModel(
            modelFile = modelFile,
            vocabFile = vocabFile,
            intraOpNumThreads = threads
        )
    }

    private fun resolveBlindCorpusDir(): File {
        val envDir = System.getenv("V9_BLIND_CORPUS_DIR")?.trim()?.takeIf { it.isNotEmpty() }
        if (envDir != null) {
            return File(envDir).also { dir ->
                check(dir.isDirectory) { "Missing V9_BLIND_CORPUS_DIR: ${dir.absolutePath}" }
            }
        }
        return listOf(
            File(DEFAULT_BLIND_CORPUS_DIR),
            File("../ml/data_cache"),
            File("ml/data_cache")
        ).firstOrNull { it.isDirectory }
            ?: error("Missing Blind-1000 corpus directory under $DEFAULT_BLIND_CORPUS_DIR or ml/data_cache")
    }

    private fun evaluateBlind1000AndComplete150(
        spansFile: File,
        completeFile: File,
        workerModels: List<V9NovelGuardModel>,
        explicitTarget: Boolean
    ): JsonObject {
        val startedMs = System.currentTimeMillis()
        val spanCorpus = gson.fromJson(spansFile.readText(Charsets.UTF_8), CorpusData::class.java)
        val rawSpanBooks = spanCorpus.books.filter { it.chapters.size >= 16 }
        val maxSpanArg = System.getenv("V9_BLIND1000_MAX_BOOKS")?.toIntOrNull()?.takeIf { it > 0 }
        val spanBooks = if (maxSpanArg != null) rawSpanBooks.take(maxSpanArg) else rawSpanBooks

        val allCompleteBooks = ArrayList<CompleteBook>()
        completeFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isNotEmpty()) {
                    val book = gson.fromJson(line, CompleteBook::class.java)
                    if (book.chapters.size >= 20) {
                        allCompleteBooks.add(book)
                    }
                }
            }
        }
        val maxCompleteArg = System.getenv("V9_COMPLETE150_MAX_BOOKS")?.toIntOrNull()?.takeIf { it > 0 }
        val completeBooks = if (maxCompleteArg != null) allCompleteBooks.take(maxCompleteArg) else allCompleteBooks

        if (maxSpanArg == null && maxCompleteArg == null) {
            check(spanBooks.size >= 700) { "blind1000 spans requires >= 700 books, got ${spanBooks.size}" }
            check(completeBooks.size >= 140 || !explicitTarget) {
                "complete150 requires >= 140 complete books, got ${completeBooks.size}"
            }
        }

        // Shared synchronized aggregators
        val aggLock = Any()
        val spanOverall = ConfusionCounters()
        val spanByCategory = LinkedHashMap<String, ConfusionCounters>()
        val spanSpliceLoc = SpliceLocalizationTracker()
        val spanBranchStats = BranchSuspensionTracker()
        val coldStartCleanCounters = ConfusionCounters()
        val coldStartForeignCounters = ConfusionCounters()

        val completeCleanOverall = ConfusionCounters()
        val completeEndAnomalyCounters = ConfusionCounters()
        val completeSpliceLoc = SpliceLocalizationTracker()
        val completeByQuartile = (1..4).associate { q -> "Q$q" to ConfusionCounters() }.toMutableMap()
        val completeByBucket = linkedMapOf(
            "medium" to ConfusionCounters(),
            "epic" to ConfusionCounters()
        )
        var completeTotalSequentialChapters = 0L
        var completeSkippedMetaStubs = 0L
        var completeSkippedQualityGate = 0L
        var completeSnapshotSaves = 0L
        var completeSnapshotReloads = 0L
        var completeMaxSnapshotBytes = 0
        var completeSumSnapshotBytes = 0L

        val allLatenciesMs = ArrayList<Double>(32_768)
        val perBookOutPath = System.getenv("V9_EVAL_PER_BOOK_OUT")?.trim()?.takeIf { it.isNotEmpty() }
        val perBookSpans = ArrayList<Pair<Int, JsonObject>>(spanBooks.size)
        val perBookComplete = ArrayList<Pair<Int, JsonObject>>(completeBooks.size)

        fun stateChar(state: V8ChapterMarkState): Char = when (state) {
            V8ChapterMarkState.NORMAL -> 'N'
            V8ChapterMarkState.WRONG -> 'W'
            V8ChapterMarkState.INCONCLUSIVE -> 'I'
            V8ChapterMarkState.NON_STORY -> 'S'
            V8ChapterMarkState.BAD_EXTRACTION -> 'B'
        }

        val sampledErrors = ArrayList<ErrorRecord>(200)
        val workerCount = workerModels.size.coerceAtLeast(1)

        fun recordSampleErrorLocked(err: ErrorRecord) {
            if (sampledErrors.size < 200) {
                sampledErrors.add(err)
            }
        }

        // Part A: 3-span Blind-1000 books + Cold-Start Ch.800
        val pool = Executors.newFixedThreadPool(workerCount)
        try {
            val spanShards = (0 until workerCount).map { wIdx ->
                spanBooks.indices.filter { it % workerCount == wIdx }
            }
            val spanFutures = spanShards.mapIndexed { wIdx, bookIndices ->
                pool.submit(Callable {
                    val model = workerModels[wIdx]
                    val recorder = RecordingAnalyzer(model)
                    val rng = Random(20261216L + wIdx)
                    val localLatencies = ArrayList<Double>(bookIndices.size * 20)
                    val localSpanOverall = ConfusionCounters()
                    val localByCat = LinkedHashMap<String, ConfusionCounters>()
                    val localColdClean = ConfusionCounters()
                    val localColdForeign = ConfusionCounters()
                    val localSpliceLoc = SpliceLocalizationTracker()
                    val localBranchStats = BranchSuspensionTracker()
                    val localErrors = ArrayList<ErrorRecord>()
                    val localPerBookSpans = ArrayList<Pair<Int, JsonObject>>(bookIndices.size)

                    fun cat(name: String): ConfusionCounters = localByCat.getOrPut(name) { ConfusionCounters() }

                    for (bIdx in bookIndices) {
                        val b = spanBooks[bIdx]
                        val sorted = b.chapters.sortedBy { it.index }
                        val early = sorted.subList(0, 6)
                        val midStart = (sorted.size / 3).coerceAtLeast(6)
                        val mid = sorted.subList(midStart, minOf(midStart + 6, sorted.size - 6))
                        val tail = sorted.subList(sorted.size - 6, sorted.size)
                        if (mid.size < 4 || tail.size < 4) continue

                        val bookSpanCounter = if (perBookOutPath != null) ConfusionCounters() else null
                        val bookByCat = if (perBookOutPath != null) LinkedHashMap<String, ConfusionCounters>() else null
                        val bookColdClean = if (perBookOutPath != null) ConfusionCounters() else null
                        val bookColdForeign = if (perBookOutPath != null) ConfusionCounters() else null
                        val bookSpliceLoc = if (perBookOutPath != null) SpliceLocalizationTracker() else null
                        val bookBranchStats = if (perBookOutPath != null) BranchSuspensionTracker() else null
                        val bookMidStates = if (perBookOutPath != null) StringBuilder() else null
                        val bookMidSortedPos = if (perBookOutPath != null) ArrayList<Int>(mid.size) else null
                        var bookTailCleanState: Char? = null

                        val samePool = spanBooks.filter { it.title != b.title && it.genre == b.genre }
                        val crossPool = spanBooks.filter { it.title != b.title && it.genre != b.genre }
                            .ifEmpty { spanBooks.filter { it.title != b.title } }
                        val sameDonor = if (samePool.isNotEmpty()) samePool[(bIdx * 7 + 3) % samePool.size] else null
                        val crossDonor = crossPool[(bIdx * 11 + 5) % crossPool.size]
                        val useSameDonor = (bIdx % 2 == 1) && (sameDonor != null)
                        val donor = if (useSameDonor) sameDonor!! else crossDonor
                        val donorChs = donor.chapters.filter { it.text.length >= 600 }.ifEmpty { donor.chapters }
                        val foreignCat = if (useSameDonor) "span_whole_foreign_same_genre" else "span_whole_foreign_cross_genre"

                        val store = InMemoryBookStore()
                        val validator = V9CognitiveChapterValidator(analyzer = recorder, memoryStore = store, qualityGate = qualityGate)
                        val sourceKey = "v9-blind-span-$bIdx"

                        // Run 1: Warm-start on early[0..4], evaluate mid[1..mid.lastIndex] (contiguous across middle span!)
                        val anchors = early.subList(0, 5).mapIndexed { i, ch -> V8ChapterInput(i, ch.title, ch.text) }
                        val midBaseIdx = 100
                        val notePosInMid = minOf(2, mid.size - 1)
                        val midInputs = mid.mapIndexed { idx, ch ->
                            val content = if (idx == notePosInMid) "${ch.text}\n$AUTHOR_NOTE_APPEND" else ch.text
                            V8ChapterInput(midBaseIdx + idx, ch.title, content)
                        }
                        val midMarkable = (1 until mid.size).map { midBaseIdx + it }.toSet()
                        recorder.clearRunRecords()
                        val midRes = validator.validateCognitive(
                            V8SourceRunRequest(
                                title = b.title,
                                author = b.author,
                                sourceKey = sourceKey,
                                chapters = anchors + listOf(V8ChapterInput(5, early[5].title, early[5].text)) + midInputs,
                                markableChapterIndexes = midMarkable,
                                contextChapterIndexes = (0..4).toSet()
                            )
                        )
                        val midMarks = midRes.runResult.marks.associateBy { it.chapterIndex }
                        for (mIdx in 1 until mid.size) {
                            val chIdx = midBaseIdx + mIdx
                            val ch = midInputs[mIdx]
                            val mark = midMarks[chIdx]
                            val diag = midRes.diagnosticsByChapterIndex[chIdx]
                            val head = recorder.consumeForChapter(ch)
                            val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                            if (state != V8ChapterMarkState.NON_STORY) {
                                val predWrong = state == V8ChapterMarkState.WRONG
                                val cName = if (mIdx == notePosInMid) "span_mid_author_note" else "span_mid_clean"
                                localSpanOverall.record(false, predWrong, state)
                                cat(cName).record(false, predWrong, state)
                                localBranchStats.recordCleanMark(chIdx, mark, midRes.runResult.needsFutureContextIndexes)
                                bookSpanCounter?.record(false, predWrong, state)
                                bookByCat?.getOrPut(cName) { ConfusionCounters() }?.record(false, predWrong, state)
                                bookBranchStats?.recordCleanMark(chIdx, mark, midRes.runResult.needsFutureContextIndexes)
                                if (perBookOutPath != null) {
                                    bookMidStates?.append(stateChar(state))
                                    bookMidSortedPos?.add(midStart + mIdx)
                                }
                                if (predWrong && localErrors.size < 40) {
                                    localErrors.add(buildErrorRecord("blind1000_spans", b.title, b.genre, b.source, cName, ch, "NORMAL", false, mark, diag, head))
                                }
                            }
                        }

                        // Run 2: Reload snapshot -> Far tail clean + splice + soup + foreign
                        val tailBaseIdx = 500
                        val cutFrac = listOf(0.30, 0.50, 0.65)[bIdx % 3]
                        val dA = donorChs[0].text
                        val dB = donorChs[1 % donorChs.size].text
                        val spliced = buildParagraphAlignedSplice(tail[2].text, dA, fraction = cutFrac)
                        val soupText = buildFragmentSoupChapter(tail[3].text, dA, dB, rng)
                        val foreignText = donorChs[2 % donorChs.size].text

                        val tailInputs = listOf(
                            V8ChapterInput(tailBaseIdx, tail[0].title, tail[0].text),
                            V8ChapterInput(tailBaseIdx + 1, tail[1].title, tail[1].text),
                            V8ChapterInput(tailBaseIdx + 2, tail[2].title, spliced.text),
                            V8ChapterInput(tailBaseIdx + 3, tail[3].title, soupText),
                            V8ChapterInput(tailBaseIdx + 4, tail[3].title, foreignText)
                        )
                        recorder.clearRunRecords()
                        val tailRes = validator.validateCognitive(
                            V8SourceRunRequest(
                                title = b.title,
                                author = b.author,
                                sourceKey = sourceKey,
                                chapters = tailInputs,
                                markableChapterIndexes = (tailBaseIdx + 1..tailBaseIdx + 4).toSet(),
                                contextChapterIndexes = emptySet()
                            )
                        )
                        val tailMarks = tailRes.runResult.marks.associateBy { it.chapterIndex }
                        val tailSpecs = listOf(
                            Triple(tailInputs[1], ExpectedChapterSpec("span_tail_clean", false), tailBaseIdx + 1),
                            Triple(tailInputs[2], ExpectedChapterSpec("span_mid_splice", true, spliced.trueCutPara), tailBaseIdx + 2),
                            Triple(tailInputs[3], ExpectedChapterSpec("span_vip_soup", true), tailBaseIdx + 3),
                            Triple(tailInputs[4], ExpectedChapterSpec(foreignCat, true), tailBaseIdx + 4)
                        )
                        for ((ch, spec, chIdx) in tailSpecs) {
                            val mark = tailMarks[chIdx]
                            val diag = tailRes.diagnosticsByChapterIndex[chIdx]
                            val head = recorder.consumeForChapter(ch)
                            val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                            if (!spec.expectedWrong && state == V8ChapterMarkState.NON_STORY) {
                                if (spec.category == "span_tail_clean") {
                                    bookTailCleanState = stateChar(state)
                                }
                                continue
                            }
                            if (spec.category == "span_tail_clean") {
                                bookTailCleanState = stateChar(state)
                            }
                            val predWrong = state == V8ChapterMarkState.WRONG
                            localSpanOverall.record(spec.expectedWrong, predWrong, state)
                            cat(spec.category).record(spec.expectedWrong, predWrong, state)
                            bookSpanCounter?.record(spec.expectedWrong, predWrong, state)
                            bookByCat?.getOrPut(spec.category) { ConfusionCounters() }?.record(spec.expectedWrong, predWrong, state)
                            if (spec.trueCutPara != null) {
                                val splitParas = splitCleanParagraphsForChapter(ch)
                                val predCut = diag?.cutParaIndex ?: head?.cutParaIndex
                                localSpliceLoc.record(predWrong, predCut, spec.trueCutPara, splitParas)
                                bookSpliceLoc?.record(predWrong, predCut, spec.trueCutPara, splitParas)
                            }
                            if (spec.expectedWrong != predWrong && localErrors.size < 40) {
                                localErrors.add(
                                    buildErrorRecord(
                                        "blind1000_spans", b.title, b.genre, b.source, spec.category, ch,
                                        if (spec.expectedWrong) "WRONG" else "NORMAL", spec.expectedWrong, mark, diag, head
                                    )
                                )
                            }
                        }

                        // Cold-Start Ch.800 (ZERO prior memory snapshot, matching production nextHead = null + quality-cleaned prevTail)
                        val coldPrev = qualityGate.inspect(V8ChapterInput(tail[1].index, tail[1].title, tail[1].text))
                            .takeIf { it.usableForStory }
                            ?.cleanText
                            ?.takeLast(V9CognitiveChapterValidator.DEFAULT_CONTEXT_SNIPPET_CHARS)
                        val coldCleanQ = qualityGate.inspect(V8ChapterInput(800, tail[2].title, tail[2].text))
                        if (coldCleanQ.usableForStory) {
                            val coldCleanParas = V9CognitiveChapterValidator.splitCleanParagraphs(coldCleanQ.cleanText)
                            val coldCleanAnalysis = recorder.analyzeChapter(prevTail = coldPrev, paragraphs = coldCleanParas, nextHead = null)
                            val coldCleanGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
                                chapterIndex = 800,
                                cleanText = coldCleanQ.cleanText,
                                analysis = coldCleanAnalysis,
                                thresholds = model.thresholds,
                                snapshot = null
                            )
                            val st = if (coldCleanGate.shouldTriggerRepair) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL
                            localColdClean.record(expectedWrong = false, predWrong = coldCleanGate.shouldTriggerRepair, state = st)
                            bookColdClean?.record(expectedWrong = false, predWrong = coldCleanGate.shouldTriggerRepair, state = st)
                        }
                        val coldBadQ = qualityGate.inspect(V8ChapterInput(800, tail[2].title, dA))
                        if (coldBadQ.usableForStory) {
                            val coldBadParas = V9CognitiveChapterValidator.splitCleanParagraphs(coldBadQ.cleanText)
                            val coldBadAnalysis = recorder.analyzeChapter(prevTail = coldPrev, paragraphs = coldBadParas, nextHead = null)
                            val coldBadGate = V9CognitiveChapterValidator.evaluateForegroundChapterGate(
                                chapterIndex = 800,
                                cleanText = coldBadQ.cleanText,
                                analysis = coldBadAnalysis,
                                thresholds = model.thresholds,
                                snapshot = null
                            )
                            val st = if (coldBadGate.shouldTriggerRepair) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL
                            localColdForeign.record(expectedWrong = true, predWrong = coldBadGate.shouldTriggerRepair, state = st)
                            bookColdForeign?.record(expectedWrong = true, predWrong = coldBadGate.shouldTriggerRepair, state = st)
                        }
                        if (perBookOutPath != null) {
                            localPerBookSpans.add(bIdx to JsonObject().apply {
                                addProperty("bIdx", bIdx)
                                addProperty("title", b.title)
                                addProperty("source", b.source)
                                addProperty("genre", b.genre)
                                addProperty("chapterCount", b.chapters.size)
                                addProperty("useSameDonor", useSameDonor)
                                addProperty("cutFrac", cutFrac)
                                add("spanOverall", bookSpanCounter!!.toJson())
                                add("byArchetype", mapToJsonObject(bookByCat!!) { it.toJson() })
                                add("coldClean", bookColdClean!!.toJson())
                                add("coldForeign", bookColdForeign!!.toJson())
                                add("spliceLoc", bookSpliceLoc!!.toRawCountsJson())
                                add("branchStats", bookBranchStats!!.toJson())
                                add("midSortedPos", gson.toJsonTree(bookMidSortedPos!!))
                                addProperty("midStates", bookMidStates!!.toString())
                                addProperty("tailCleanSortedPos", sorted.size - 5)
                                if (bookTailCleanState != null) {
                                    addProperty("tailCleanState", bookTailCleanState.toString())
                                }
                            })
                        }
                    }

                    localLatencies.addAll(recorder.allLatenciesMs)
                    synchronized(aggLock) {
                        spanOverall.addFrom(localSpanOverall)
                        localByCat.forEach { (k, v) -> spanByCategory.getOrPut(k) { ConfusionCounters() }.addFrom(v) }
                        coldStartCleanCounters.addFrom(localColdClean)
                        coldStartForeignCounters.addFrom(localColdForeign)
                        spanSpliceLoc.addFrom(localSpliceLoc)
                        spanBranchStats.addFrom(localBranchStats)
                        allLatenciesMs.addAll(localLatencies)
                        localErrors.forEach(::recordSampleErrorLocked)
                        perBookSpans.addAll(localPerBookSpans)
                    }
                })
            }
            spanFutures.forEach { it.get() }

            // Part B: 100%-Complete 150 Sequential Unbroken Endurance Books (Ch.1 -> Final Chapter)
            val completeShards = (0 until workerCount).map { wIdx ->
                completeBooks.indices.filter { it % workerCount == wIdx }
            }
            val completeFutures = completeShards.mapIndexed { wIdx, bookIndices ->
                pool.submit(Callable {
                    val model = workerModels[wIdx]
                    val recorder = RecordingAnalyzer(model)
                    val rng = Random(99100L + wIdx)
                    val localClean = ConfusionCounters()
                    val localEndAnom = ConfusionCounters()
                    val localEndSpliceLoc = SpliceLocalizationTracker()
                    val localQuartiles = (1..4).associate { q -> "Q$q" to ConfusionCounters() }
                    val localBuckets = linkedMapOf("medium" to ConfusionCounters(), "epic" to ConfusionCounters())
                    val localLat = ArrayList<Double>(16_384)
                    val localErrors = ArrayList<ErrorRecord>()
                    var seqChaptersCount = 0L
                    var skippedMeta = 0L
                    var skippedQuality = 0L
                    var saves = 0L
                    var reloads = 0L
                    var maxSnapBytes = 0
                    var sumSnapBytes = 0L
                    val localPerBookComplete = ArrayList<Pair<Int, JsonObject>>(bookIndices.size)

                    for (bIdx in bookIndices) {
                        val b = completeBooks[bIdx]
                        val sorted = b.chapters.sortedBy { it.index }
                        val usableStory = ArrayList<CompleteChapter>()
                        val usableSortedPos = ArrayList<Int>(sorted.size)
                        var bookSkippedMeta = 0L
                        var bookSkippedQuality = 0L
                        for (sPos in sorted.indices) {
                            val c = sorted[sPos]
                            if (c.isNotice || c.hasPiratePlaceholder || c.isShortStub) {
                                skippedMeta++
                                bookSkippedMeta++
                                continue
                            }
                            if (!qualityGate.inspect(V8ChapterInput(c.index, c.title, c.text)).usableForStory) {
                                skippedQuality++
                                bookSkippedQuality++
                                continue
                            }
                            usableStory.add(c)
                            usableSortedPos.add(sPos)
                        }
                        if (usableStory.size < 16) {
                            if (perBookOutPath != null) {
                                localPerBookComplete.add(bIdx to JsonObject().apply {
                                    addProperty("bIdx", bIdx)
                                    addProperty("title", b.title)
                                    addProperty("source", b.source)
                                    addProperty("genre", b.genre)
                                    addProperty("lengthBucket", b.lengthBucket)
                                    addProperty("rawChapterCount", sorted.size)
                                    addProperty("usableStoryCount", usableStory.size)
                                    addProperty("evaluated", false)
                                    addProperty("skippedMetaStubs", bookSkippedMeta)
                                    addProperty("skippedQualityGate", bookSkippedQuality)
                                })
                            }
                            continue
                        }

                        val bookClean = if (perBookOutPath != null) ConfusionCounters() else null
                        val bookEndAnom = if (perBookOutPath != null) ConfusionCounters() else null
                        val bookQuartiles = if (perBookOutPath != null) (1..4).associate { q -> "Q$q" to ConfusionCounters() } else null
                        val bookSpliceLoc = if (perBookOutPath != null) SpliceLocalizationTracker() else null
                        val chSortedPos = if (perBookOutPath != null) ArrayList<Int>(usableStory.size) else null
                        val chOrigIdx = if (perBookOutPath != null) ArrayList<Int>(usableStory.size) else null
                        val chStates = if (perBookOutPath != null) StringBuilder(usableStory.size) else null
                        val chQuartiles = if (perBookOutPath != null) StringBuilder(usableStory.size) else null
                        val lateStates = if (perBookOutPath != null) LinkedHashMap<String, String>() else null
                        var bookSaves = 0L
                        var bookReloads = 0L
                        var bookMaxSnap = 0
                        var bookSumSnap = 0L
                        var lateUsedSameDonor = false

                        val anchorCount = 5
                        val store = InMemoryBookStore()
                        val validator = V9CognitiveChapterValidator(analyzer = recorder, memoryStore = store, qualityGate = qualityGate)
                        val sourceKey = "v9-complete-${b.lengthBucket}-$bIdx"
                        val bucketCounter = localBuckets[b.lengthBucket] ?: localBuckets.getValue("medium")
                        val totalEvalCount = usableStory.size - anchorCount
                        val memKey = V9CognitiveChapterValidator.buildBookMemoryKey(sourceKey, b.title, b.author)

                        // Sequential 50-chapter batches exercising disk-equivalent byte serialization round-trips
                        val chunkSize = 50
                        var cursor = anchorCount
                        var isFirstBatch = true
                        while (cursor < usableStory.size) {
                            val endExclusive = minOf(cursor + chunkSize, usableStory.size)
                            val batchInputs = if (isFirstBatch) {
                                (0 until endExclusive).map { pos ->
                                    val c = usableStory[pos]
                                    V8ChapterInput(pos, c.title, c.text)
                                }
                            } else {
                                // Include previous chapter as non-markable prevTail bridge
                                ((cursor - 1) until endExclusive).map { pos ->
                                    val c = usableStory[pos]
                                    V8ChapterInput(pos, c.title, c.text)
                                }
                            }
                            val markable = (cursor until endExclusive).toSet()
                            val ctx = if (isFirstBatch) (0 until anchorCount).toSet() else emptySet()

                            if (!isFirstBatch) {
                                val loadedSnap = store.load(memKey)
                                check(loadedSnap != null && loadedSnap.confirmedChapterCount > 0) {
                                    "Snapshot reload failed mid-book for ${b.title} at pos=$cursor"
                                }
                                reloads++
                                bookReloads++
                            }

                            recorder.clearRunRecords()
                            val run = validator.validateCognitive(
                                V8SourceRunRequest(
                                    title = b.title,
                                    author = b.author,
                                    sourceKey = sourceKey,
                                    chapters = batchInputs,
                                    markableChapterIndexes = markable,
                                    contextChapterIndexes = ctx
                                )
                            )
                            val bytes = run.memorySnapshot.toBytes()
                            saves++
                            bookSaves++
                            sumSnapBytes += bytes.size
                            bookSumSnap += bytes.size
                            if (bytes.size > maxSnapBytes) maxSnapBytes = bytes.size
                            if (bytes.size > bookMaxSnap) bookMaxSnap = bytes.size
                            check(bytes.size <= 60 * 1024) {
                                "Snapshot exceeded 60KB cap (${bytes.size} bytes) for ${b.title}"
                            }

                            val marks = run.runResult.marks.associateBy { it.chapterIndex }
                            for (pos in cursor until endExclusive) {
                                val c = usableStory[pos]
                                val mark = marks[pos]
                                val diag = run.diagnosticsByChapterIndex[pos]
                                val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                                seqChaptersCount++
                                val rel = (pos - anchorCount).toDouble() / maxOf(1, totalEvalCount).toDouble()
                                val qKey = when {
                                    rel < 0.25 -> "Q1"
                                    rel < 0.50 -> "Q2"
                                    rel < 0.75 -> "Q3"
                                    else -> "Q4"
                                }
                                if (perBookOutPath != null) {
                                    chSortedPos?.add(usableSortedPos[pos])
                                    chOrigIdx?.add(c.index)
                                    chStates?.append(stateChar(state))
                                    chQuartiles?.append(qKey[1])
                                }
                                if (state != V8ChapterMarkState.NON_STORY) {
                                    val predWrong = state == V8ChapterMarkState.WRONG
                                    localClean.record(false, predWrong, state)
                                    localQuartiles.getValue(qKey).record(false, predWrong, state)
                                    bucketCounter.record(false, predWrong, state)
                                    bookClean?.record(false, predWrong, state)
                                    bookQuartiles?.getValue(qKey)?.record(false, predWrong, state)
                                    if (predWrong && localErrors.size < 40) {
                                        val chIn = V8ChapterInput(pos, c.title, c.text)
                                        val head = recorder.consumeForChapter(chIn)
                                        localErrors.add(
                                            buildErrorRecord(
                                                "complete150_seq", b.title, b.genre, b.source,
                                                "${b.lengthBucket}_$qKey", chIn, "NORMAL", false, mark, diag, head
                                            )
                                        )
                                    }
                                }
                            }
                            cursor = endExclusive
                            isFirstBatch = false
                        }

                        // Late-book corruption check against the end-of-book converged Titans/HippoRAG snapshot
                        val donorPool = completeBooks.filter { it.title != b.title }
                        val samePool = donorPool.filter { it.genre == b.genre }
                        val crossPool = donorPool.filter { it.genre != b.genre }.ifEmpty { donorPool }
                        val sameDonor = if (samePool.isNotEmpty()) samePool[(bIdx * 5 + 3) % samePool.size] else null
                        val crossDonor = if (crossPool.isNotEmpty()) crossPool[(bIdx * 7 + 5) % crossPool.size] else null
                        if (crossDonor != null) {
                            val dBook = if (bIdx % 2 == 1 && sameDonor != null) sameDonor else crossDonor
                            lateUsedSameDonor = (bIdx % 2 == 1 && sameDonor != null)
                            val dCh = dBook.chapters.filter { !it.isNotice && !it.hasPiratePlaceholder && it.text.length >= 600 }
                                .ifEmpty { dBook.chapters }.first()
                            val dChB = dBook.chapters.filter { !it.isNotice && !it.hasPiratePlaceholder && it.text.length >= 600 }
                                .ifEmpty { dBook.chapters }.last()
                            val baseTail = usableStory.last()
                            val basePrev = usableStory[usableStory.size - 2]
                            val spliced = buildParagraphAlignedSplice(baseTail.text, dCh.text, fraction = 0.50)
                            val soup = buildFragmentSoupChapter(baseTail.text, dCh.text, dChB.text, rng)

                            val basePos = usableStory.size - 1
                            val lateInputs = listOf(
                                V8ChapterInput(basePos, basePrev.title, basePrev.text),
                                V8ChapterInput(basePos + 1, baseTail.title, dCh.text),
                                V8ChapterInput(basePos + 2, baseTail.title, spliced.text),
                                V8ChapterInput(basePos + 3, baseTail.title, soup)
                            )
                            recorder.clearRunRecords()
                            val lateRes = validator.validateCognitive(
                                V8SourceRunRequest(
                                    title = b.title,
                                    author = b.author,
                                    sourceKey = sourceKey,
                                    chapters = lateInputs,
                                    markableChapterIndexes = setOf(basePos + 1, basePos + 2, basePos + 3),
                                    contextChapterIndexes = emptySet()
                                )
                            )
                            val lateMarks = lateRes.runResult.marks.associateBy { it.chapterIndex }
                            val lateSpecs = listOf(
                                Triple(lateInputs[1], null as Int?, basePos + 1),
                                Triple(lateInputs[2], spliced.trueCutPara as Int?, basePos + 2),
                                Triple(lateInputs[3], null as Int?, basePos + 3)
                            )
                            for ((chIn, cutTrue, chIdx) in lateSpecs) {
                                val mark = lateMarks[chIdx]
                                val diag = lateRes.diagnosticsByChapterIndex[chIdx]
                                val head = recorder.consumeForChapter(chIn)
                                val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                                val predWrong = state == V8ChapterMarkState.WRONG
                                localEndAnomalyUpdate(localEndAnom, predWrong, state)
                                bookEndAnom?.record(expectedWrong = true, predWrong = predWrong, state = state)
                                if (perBookOutPath != null) {
                                    val lKey = when (chIdx) {
                                        basePos + 1 -> "foreign"
                                        basePos + 2 -> "splice"
                                        else -> "soup"
                                    }
                                    lateStates?.set(lKey, stateChar(state).toString())
                                }
                                if (cutTrue != null) {
                                    val splitParas = splitCleanParagraphsForChapter(chIn)
                                    val predCut = diag?.cutParaIndex ?: head?.cutParaIndex
                                    localEndSpliceLoc.record(predWrong, predCut, cutTrue, splitParas)
                                    bookSpliceLoc?.record(predWrong, predCut, cutTrue, splitParas)
                                }
                                if (!predWrong && localErrors.size < 40) {
                                    localErrors.add(
                                        buildErrorRecord(
                                            "complete150_late_anom", b.title, b.genre, b.source,
                                            b.lengthBucket, chIn, "WRONG", true, mark, diag, head
                                        )
                                    )
                                }
                            }
                        }
                        if (perBookOutPath != null) {
                            localPerBookComplete.add(bIdx to JsonObject().apply {
                                addProperty("bIdx", bIdx)
                                addProperty("title", b.title)
                                addProperty("source", b.source)
                                addProperty("genre", b.genre)
                                addProperty("lengthBucket", b.lengthBucket)
                                addProperty("rawChapterCount", sorted.size)
                                addProperty("usableStoryCount", usableStory.size)
                                addProperty("anchorCount", anchorCount)
                                addProperty("lastUsableSortedPos", usableSortedPos.last())
                                addProperty("evaluated", true)
                                addProperty("skippedMetaStubs", bookSkippedMeta)
                                addProperty("skippedQualityGate", bookSkippedQuality)
                                addProperty("snapshotSaves", bookSaves)
                                addProperty("snapshotReloads", bookReloads)
                                addProperty("maxSnapshotBytes", bookMaxSnap)
                                addProperty("sumSnapshotBytes", bookSumSnap)
                                add("cleanOverall", bookClean!!.toJson())
                                add("cleanByQuartile", mapToJsonObject(bookQuartiles!!) { it.toJson() })
                                add("chapterSortedPos", gson.toJsonTree(chSortedPos!!))
                                add("chapterOrigIdx", gson.toJsonTree(chOrigIdx!!))
                                addProperty("chapterStates", chStates!!.toString())
                                addProperty("chapterQuartiles", chQuartiles!!.toString())
                                add("lateAnomOverall", bookEndAnom!!.toJson())
                                addProperty("lateUsedSameDonor", lateUsedSameDonor)
                                add("lateStates", gson.toJsonTree(lateStates!!))
                                add("lateSpliceLoc", bookSpliceLoc!!.toRawCountsJson())
                            })
                        }
                    }

                    localLat.addAll(recorder.allLatenciesMs)
                    synchronized(aggLock) {
                        completeCleanOverall.addFrom(localClean)
                        completeEndAnomalyCounters.addFrom(localEndAnom)
                        completeSpliceLoc.addFrom(localEndSpliceLoc)
                        localQuartiles.forEach { (k, v) -> completeByQuartile.getValue(k).addFrom(v) }
                        localBuckets.forEach { (k, v) -> completeByBucket.getValue(k).addFrom(v) }
                        completeTotalSequentialChapters += seqChaptersCount
                        completeSkippedMetaStubs += skippedMeta
                        completeSkippedQualityGate += skippedQuality
                        completeSnapshotSaves += saves
                        completeSnapshotReloads += reloads
                        if (maxSnapBytes > completeMaxSnapshotBytes) completeMaxSnapshotBytes = maxSnapBytes
                        completeSumSnapshotBytes += sumSnapBytes
                        allLatenciesMs.addAll(localLat)
                        localErrors.forEach(::recordSampleErrorLocked)
                        perBookComplete.addAll(localPerBookComplete)
                    }
                })
            }
            completeFutures.forEach { it.get() }
        } finally {
            pool.shutdown()
        }

        if (perBookOutPath != null) {
            val perBookRoot = JsonObject().apply {
                addProperty("suite", SUITE_BLIND_1000)
                addProperty("spanBooksEvaluated", spanBooks.size)
                addProperty("completeBooksEvaluated", completeBooks.size)
                add("blind1000", gson.toJsonTree(perBookSpans.sortedBy { it.first }.map { it.second }))
                add("complete150", gson.toJsonTree(perBookComplete.sortedBy { it.first }.map { it.second }))
            }
            writeTextAtomic(File(perBookOutPath), gson.toJson(perBookRoot))
            println("WROTE_V9_PER_BOOK_METRICS $perBookOutPath spans=${perBookSpans.size} complete=${perBookComplete.size}")
        }

        val combinedOverall = ConfusionCounters().apply {
            addFrom(spanOverall)
            addFrom(completeCleanOverall)
            addFrom(completeEndAnomalyCounters)
        }
        val elapsedMs = System.currentTimeMillis() - startedMs
        val latStats = computeLatencyStats(allLatenciesMs)
        val medFpr = completeByBucket.getValue("medium").fpr
        val epicFpr = completeByBucket.getValue("epic").fpr
        val meanSnapBytes = if (completeSnapshotSaves > 0) completeSumSnapshotBytes.toDouble() / completeSnapshotSaves else 0.0

        println(
            String.format(
                Locale.ROOT,
                "V9_EVAL_BLIND1000 spansBooks=%d spansF1=%.4f spansFPR=%.4f coldCleanFPR=%.4f completeBooks=%d seqChs=%d seqFPR=%.4f(med=%.4f,epic=%.4f) lateRecall=%.4f maxSnapBytes=%d overallF1=%.4f overallFPR=%.4f meanMs=%.2f elapsedMs=%d",
                spanBooks.size, spanOverall.f1, spanOverall.fpr, coldStartCleanCounters.fpr,
                completeBooks.size, completeTotalSequentialChapters, completeCleanOverall.fpr, medFpr, epicFpr,
                completeEndAnomalyCounters.recall, completeMaxSnapshotBytes,
                combinedOverall.f1, combinedOverall.fpr, latStats.meanMs, elapsedMs
            )
        )

        return JsonObject().apply {
            addProperty("suite", SUITE_BLIND_1000)
            addProperty("spansPath", spansFile.absolutePath)
            addProperty("completePath", completeFile.absolutePath)
            addProperty("spanBooksEvaluated", spanBooks.size)
            addProperty("completeBooksEvaluated", completeBooks.size)
            addProperty("elapsedMs", elapsedMs)
            add("overall", combinedOverall.toJson())
            add("latencyMsPerChapter", latStats.toJson())
            add("blindSpans", JsonObject().apply {
                add("overall", spanOverall.toJson())
                add("byArchetype", mapToJsonObject(spanByCategory) { it.toJson() })
                add("spliceLocalization", spanSpliceLoc.toJson())
                add("branchSuspension", spanBranchStats.toJson())
                add("coldStartCh800", JsonObject().apply {
                    add("clean", coldStartCleanCounters.toJson())
                    add("foreign", coldStartForeignCounters.toJson())
                })
            })
            add("complete150Sequential", JsonObject().apply {
                add("cleanSequentialOverall", completeCleanOverall.toJson())
                add("lateBookAnomalyStress", completeEndAnomalyCounters.toJson())
                add("lateBookSpliceLocalization", completeSpliceLoc.toJson())
                add("cleanByQuartile", mapToJsonObject(completeByQuartile) { it.toJson() })
                add("cleanByLengthBucket", mapToJsonObject(completeByBucket) { it.toJson() })
                addProperty("totalSequentialStoryChapters", completeTotalSequentialChapters)
                addProperty("skippedMetaNoticeOrStubChapters", completeSkippedMetaStubs)
                addProperty("skippedQualityGateChapters", completeSkippedQualityGate)
                addProperty("snapshotSaves", completeSnapshotSaves)
                addProperty("snapshotReloads", completeSnapshotReloads)
                addProperty("maxSnapshotBytes", completeMaxSnapshotBytes)
                addProperty("meanSnapshotBytes", meanSnapBytes)
            })
            addProperty("errorSampleCount", sampledErrors.size)
            add("errors", gson.toJsonTree(sampledErrors))
        }
    }

    private fun localEndAnomalyUpdate(counter: ConfusionCounters, predWrong: Boolean, state: V8ChapterMarkState) {
        counter.record(expectedWrong = true, predWrong = predWrong, state = state)
    }

    private fun requireSuiteEnabled(suiteName: String): Pair<Boolean, Set<String>> {
        assumeTrue("set V9_RUN_EVAL=1 to run V9 blind corpus eval", System.getenv("V9_RUN_EVAL") == "1")
        val rawTarget = System.getenv("V9_EVAL_TARGET")?.trim().orEmpty()
        val parsed = parseEvalTargets(rawTarget)
        assumeTrue("V9_EVAL_TARGET ($rawTarget) excludes $suiteName", suiteName in parsed.targets)
        return parsed.explicitSingleOrList to parsed.targets
    }

    private fun parseEvalTargets(raw: String): ParsedTargets {
        if (raw.isBlank() || raw.equals("all", ignoreCase = true)) {
            return ParsedTargets(explicitSingleOrList = false, targets = ALL_SUITES)
        }
        val tokens = raw.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        require(tokens.isNotEmpty()) { "Invalid empty V9_EVAL_TARGET='$raw'" }
        val unknown = tokens.filterNot { it in ALL_SUITES }
        require(unknown.isEmpty()) {
            "Unsupported V9_EVAL_TARGET tokens $unknown; expected one of $ALL_SUITES or 'all'"
        }
        return ParsedTargets(explicitSingleOrList = true, targets = tokens.toLinkedSet())
    }

    private fun openConfiguredModel(): Pair<File, V9NovelGuardModel> {
        val modelDir = resolveConfiguredModelDir()
        return modelDir to openModelInDir(modelDir)
    }

    private fun resolveBgeCorpusDir(): File {
        val dir = File(
            System.getenv("V9_BGE_CORPUS_DIR")?.trim()?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_BGE_CORPUS_DIR
        )
        check(dir.isDirectory) { "Missing BGE corpus directory: ${dir.absolutePath}" }
        return dir
    }

    private fun resolveLiveCorpusDir(): File {
        val dir = File(
            System.getenv("V9_LIVE_CORPUS_DIR")?.trim()?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_LIVE_CORPUS_DIR
        )
        check(dir.isDirectory) { "Missing live pirate corpus directory: ${dir.absolutePath}" }
        return dir
    }

    private fun evaluateSequenceCorpus(
        suiteName: String,
        corpusFile: File,
        model: V9NovelGuardModel,
        minRequiredBooks: Int,
        explicitTarget: Boolean
    ): JsonObject {
        val startedMs = System.currentTimeMillis()
        val corpus = gson.fromJson(corpusFile.readText(Charsets.UTF_8), CorpusData::class.java)
        val allBooks = corpus.books.filter { it.chapters.size >= 14 }
        val blocks = allBooks.associateWith { contiguousWindow(it) }
        val evalBooks = allBooks.filter { blocks.getValue(it).size >= 15 }
        check(evalBooks.size >= minRequiredBooks) {
            "$suiteName requires >= $minRequiredBooks books with >=15 contiguous chapters, got ${evalBooks.size}"
        }

        val rng = Random(42)
        val recorder = RecordingAnalyzer(model)
        val store = InMemoryBookStore()
        val validator = V9CognitiveChapterValidator(analyzer = recorder, memoryStore = store, qualityGate = qualityGate)

        val overall = ConfusionCounters()
        val byCategory = LinkedHashMap<String, ConfusionCounters>()
        val byGenre = LinkedHashMap<String, ConfusionCounters>()
        val errors = ArrayList<ErrorRecord>()
        val spliceLoc = SpliceLocalizationTracker()
        val branchStats = BranchSuspensionTracker()
        var tailBoundaryExpected = 0
        var tailBoundaryExact = 0
        var tailBoundaryErrors = 0
        var isoExtrapolationRegressions = 0

        val isoDupBooks = selectSequenceBooks(evalBooks)

        fun categoryCounter(name: String): ConfusionCounters =
            byCategory.getOrPut(name) { ConfusionCounters() }

        fun genreCounter(genre: String): ConfusionCounters =
            byGenre.getOrPut(genre.ifBlank { "unknown" }) { ConfusionCounters() }

        fun evaluateAndRecordSequence(
            book: CorpusBook,
            sourceKey: String,
            chapters: List<V8ChapterInput>,
            markableIndexes: Set<Int>,
            contextIndexes: Set<Int>,
            specsByIndex: Map<Int, ExpectedChapterSpec>,
            trackBranchStats: Boolean = false
        ): V9CognitiveRunResult {
            recorder.clearRunRecords()
            val run = validator.validateCognitive(
                V8SourceRunRequest(
                    title = book.title,
                    author = book.author,
                    sourceKey = sourceKey,
                    chapters = chapters,
                    markableChapterIndexes = markableIndexes,
                    contextChapterIndexes = contextIndexes
                )
            )
            val chapterByIdx = chapters.associateBy { it.index }
            val marksByIdx = run.runResult.marks.associateBy { it.chapterIndex }

            for (idx in markableIndexes.sorted()) {
                val spec = specsByIndex.getValue(idx)
                val ch = chapterByIdx.getValue(idx)
                val mark = marksByIdx[idx]
                val diag = run.diagnosticsByChapterIndex[idx]
                val head = recorder.consumeForChapter(ch)
                val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                val predWrong = state == V8ChapterMarkState.WRONG

                overall.record(spec.expectedWrong, predWrong, state)
                categoryCounter(spec.category).record(spec.expectedWrong, predWrong, state)
                genreCounter(book.genre).record(spec.expectedWrong, predWrong, state)

                if (trackBranchStats && !spec.expectedWrong) {
                    branchStats.recordCleanMark(idx, mark, run.runResult.needsFutureContextIndexes)
                }

                if (spec.trueCutPara != null) {
                    spliceLoc.record(
                        detectedWrong = predWrong,
                        predCutPara = diag?.cutParaIndex ?: head?.cutParaIndex,
                        trueCutPara = spec.trueCutPara,
                        paragraphs = splitCleanParagraphsForChapter(ch)
                    )
                }

                if (spec.expectedWrong != predWrong) {
                    errors.add(
                        buildErrorRecord(
                            suite = suiteName,
                            bookTitle = book.title,
                            genre = book.genre,
                            source = book.source,
                            category = spec.category,
                            chapter = ch,
                            expectedLabel = if (spec.expectedWrong) "WRONG" else "NORMAL",
                            expectedWrong = spec.expectedWrong,
                            mark = mark,
                            diag = diag,
                            head = head
                        )
                    )
                }
            }
            return run
        }

        evalBooks.forEachIndexed { idx, book ->
            val block = blocks.getValue(book)
            val seqBlock = block.take(15)
            val sameDonor = evalBooks.firstOrNull { it.title != book.title && it.genre == book.genre }
            val crossDonor = evalBooks.firstOrNull { it.title != book.title && it.genre != book.genre }
                ?: evalBooks.first { it.title != book.title }
            val useSameDonor = idx % 2 == 1 && sameDonor != null
            val donor = if (useSameDonor) sameDonor!! else crossDonor
            val donorChapters = blocks.getValue(donor).take(5)
            val foreignCategory = if (useSameDonor) "whole_foreign_same_genre" else "whole_foreign_cross_genre"

            // 1. Contiguous clean (5..11, with author note on 7) + Whole-chapter foreign tail (12..14)
            val seq1Chapters = seqBlock.mapIndexed { i, ch ->
                val text = when {
                    i == 7 -> "${ch.text}\n$AUTHOR_NOTE_APPEND"
                    i in 12..14 -> donorChapters[i - 12].text
                    else -> ch.text
                }
                V8ChapterInput(i, ch.title, text)
            }
            val seq1Specs = (5..14).associateWith { i ->
                when {
                    i == 7 -> ExpectedChapterSpec("contiguous_author_note", expectedWrong = false)
                    i in 12..14 -> ExpectedChapterSpec(foreignCategory, expectedWrong = true)
                    else -> ExpectedChapterSpec("contiguous_clean", expectedWrong = false)
                }
            }
            val seq1Res = evaluateAndRecordSequence(
                book = book,
                sourceKey = "v9-$suiteName-seq1-$idx",
                chapters = seq1Chapters,
                markableIndexes = (5..14).toSet(),
                contextIndexes = (0..4).toSet(),
                specsByIndex = seq1Specs
            )
            tailBoundaryExpected++
            val boundary = seq1Res.runResult.firstBadTailOrdinal
            if (boundary == 13) {
                tailBoundaryExact++
            } else if (boundary != null) {
                tailBoundaryErrors += abs(boundary - 13)
            }

            // 2. POV Cutaway sequence: 0..4 anchors, 5..7 contiguous, 8..9 far same-book POV, 10 bridge back
            val povFarPair = selectFarSameBookPair(book, block)
            val povChapters = listOf(
                seqBlock[0], seqBlock[1], seqBlock[2], seqBlock[3], seqBlock[4],
                seqBlock[5], seqBlock[6], seqBlock[7],
                povFarPair.first, povFarPair.second,
                seqBlock[8]
            ).mapIndexed { i, ch -> V8ChapterInput(i, ch.title, ch.text) }
            val povSpecs = (5..10).associateWith { i ->
                when (i) {
                    in 5..7 -> ExpectedChapterSpec("contiguous_clean", expectedWrong = false)
                    in 8..9 -> ExpectedChapterSpec("pov_cutaway", expectedWrong = false)
                    else -> ExpectedChapterSpec("pov_cutaway_bridge", expectedWrong = false)
                }
            }
            evaluateAndRecordSequence(
                book = book,
                sourceKey = "v9-$suiteName-pov-$idx",
                chapters = povChapters,
                markableIndexes = (5..10).toSet(),
                contextIndexes = (0..4).toSet(),
                specsByIndex = povSpecs,
                trackBranchStats = true
            )

            // 3. Mid-chapter splice (30%/50%/65% + heading variant) + VIP sentence soup
            val cutFrac = listOf(0.30, 0.50, 0.65)[idx % 3]
            val withHeading = idx % 4 == 3
            val spliceBase = seqBlock[10]
            val spliced = buildParagraphAlignedSplice(
                baseText = spliceBase.text,
                donorText = donorChapters[0].text,
                fraction = cutFrac,
                headingLine = if (withHeading) "第328章 异界风暴突袭" else null
            )
            val spliceCategory = when {
                withHeading -> "mid_splice_heading"
                useSameDonor -> "mid_splice_same_genre"
                else -> "mid_splice_cross_genre"
            }
            val soupA = buildFragmentSoupChapter(seqBlock[11].text, donorChapters[1].text, donorChapters[2].text, rng)
            val soupB = buildFragmentSoupChapter(seqBlock[12].text, donorChapters[2].text, donorChapters[3].text, rng)
            val seq3Chapters = (0..9).map { i -> V8ChapterInput(i, seqBlock[i].title, seqBlock[i].text) } + listOf(
                V8ChapterInput(10, spliceBase.title, spliced.text),
                V8ChapterInput(11, seqBlock[11].title, soupA),
                V8ChapterInput(12, seqBlock[12].title, soupB)
            )
            val seq3Specs = mapOf(
                8 to ExpectedChapterSpec("contiguous_clean", expectedWrong = false),
                9 to ExpectedChapterSpec("contiguous_clean", expectedWrong = false),
                10 to ExpectedChapterSpec(spliceCategory, expectedWrong = true, trueCutPara = spliced.trueCutPara),
                11 to ExpectedChapterSpec("vip_soup", expectedWrong = true),
                12 to ExpectedChapterSpec("vip_soup", expectedWrong = true)
            )
            evaluateAndRecordSequence(
                book = book,
                sourceKey = "v9-$suiteName-splice-$idx",
                chapters = seq3Chapters,
                markableIndexes = setOf(8, 9, 10, 11, 12),
                contextIndexes = (0..4).toSet(),
                specsByIndex = seq3Specs
            )
        }

        // 4. Isolated single-chapter glitch (zero extrapolation) + Exact duplicate detection on genre subset
        isoDupBooks.forEachIndexed { idx, book ->
            val seqBlock = blocks.getValue(book).take(15)
            val donor = evalBooks.firstOrNull { it.title != book.title && it.genre != book.genre }
                ?: evalBooks.first { it.title != book.title }
            val donorCh = blocks.getValue(donor).first()

            val isoChapters = seqBlock.mapIndexed { i, ch ->
                V8ChapterInput(i, ch.title, if (i == 8) donorCh.text else ch.text)
            }
            val isoSpecs = (5..14).associateWith { i ->
                when {
                    i == 8 -> ExpectedChapterSpec("isolated_wrong", expectedWrong = true)
                    i > 8 -> ExpectedChapterSpec("isolated_clean_after", expectedWrong = false)
                    else -> ExpectedChapterSpec("contiguous_clean", expectedWrong = false)
                }
            }
            val isoRun = evaluateAndRecordSequence(
                book = book,
                sourceKey = "v9-$suiteName-iso-$idx",
                chapters = isoChapters,
                markableIndexes = (5..14).toSet(),
                contextIndexes = (0..4).toSet(),
                specsByIndex = isoSpecs
            )
            val wrongAfter = (9..14).any { i ->
                isoRun.runResult.marks.firstOrNull { it.chapterIndex == i }?.state == V8ChapterMarkState.WRONG
            }
            if (isoRun.runResult.firstBadTailOrdinal != null || wrongAfter) {
                isoExtrapolationRegressions++
            }

            val dupChapters = seqBlock.mapIndexed { i, ch ->
                V8ChapterInput(i, ch.title, if (i == 14) seqBlock[1].text else ch.text)
            }
            val dupSpecs = mapOf(
                13 to ExpectedChapterSpec("contiguous_clean", expectedWrong = false),
                14 to ExpectedChapterSpec("exact_duplicate", expectedWrong = true)
            )
            evaluateAndRecordSequence(
                book = book,
                sourceKey = "v9-$suiteName-dup-$idx",
                chapters = dupChapters,
                markableIndexes = setOf(13, 14),
                contextIndexes = (0..4).toSet(),
                specsByIndex = dupSpecs
            )
        }

        val elapsedMs = System.currentTimeMillis() - startedMs
        val latStats = computeLatencyStats(recorder.allLatenciesMs)
        println(
            String.format(
                Locale.ROOT,
                "V9_EVAL_%s books=%d TP=%d FP=%d FN=%d TN=%d P=%.4f R=%.4f F1=%.4f FPR=%.4f p50Ms=%.2f p90Ms=%.2f meanMs=%.2f elapsedMs=%d",
                suiteName.uppercase(Locale.ROOT), evalBooks.size,
                overall.tp, overall.fp, overall.fn, overall.tn,
                overall.precision, overall.recall, overall.f1, overall.fpr,
                latStats.p50Ms, latStats.p90Ms, latStats.meanMs, elapsedMs
            )
        )

        return JsonObject().apply {
            addProperty("suite", suiteName)
            addProperty("corpusPath", corpusFile.absolutePath)
            addProperty("explicitTarget", explicitTarget)
            addProperty("totalBooksInCorpus", corpus.books.size)
            addProperty("evaluatedBooks", evalBooks.size)
            addProperty("isoDupBooksEvaluated", isoDupBooks.size)
            addProperty("elapsedMs", elapsedMs)
            add("overall", overall.toJson())
            add("latencyMsPerChapter", latStats.toJson())
            add("byArchetype", mapToJsonObject(byCategory) { it.toJson() })
            add("byGenre", mapToJsonObject(byGenre) { it.toJson() })
            add("spliceLocalization", spliceLoc.toJson())
            add("branchSuspension", branchStats.toJson())
            add("tailBoundary", JsonObject().apply {
                addProperty("expectedCount", tailBoundaryExpected)
                addProperty("exactBoundaryCount", tailBoundaryExact)
                addProperty("exactBoundaryRate", rate(tailBoundaryExact, tailBoundaryExpected))
                addProperty("totalAbsBoundaryOffsetError", tailBoundaryErrors)
                addProperty("isolatedExtrapolationRegressions", isoExtrapolationRegressions)
            })
            addProperty("errorCount", errors.size)
            add("errors", gson.toJsonTree(errors))
        }
    }

    private fun evaluateWideSpan40(corpusFile: File, model: V9NovelGuardModel): JsonObject {
        val startedMs = System.currentTimeMillis()
        val wsCorpus = gson.fromJson(corpusFile.readText(Charsets.UTF_8), WideSpanCorpusData::class.java)
        val books = wsCorpus.books.filter { it.anchors.size >= 4 && it.tail.isNotEmpty() }
        check(books.size >= 4) { "Need >= 4 wide-span books with anchors & tail, got ${books.size}" }

        var totalFront = 0
        var excludedFront = 0
        var totalAnchors = 0
        var cleanAnchorTotal = 0
        val cleanAnchorsByBook = LinkedHashMap<WideSpanBook, List<CorpusChapter>>()

        for (b in books) {
            for (ch in b.rawFront) {
                totalFront++
                if (!qualityGate.inspect(V8ChapterInput(ch.index, ch.title, ch.text)).usableForStory) {
                    excludedFront++
                }
            }
            totalAnchors += b.anchors.size
            val cleanAnchors = b.anchors.filter { ch ->
                qualityGate.inspect(V8ChapterInput(ch.index, ch.title, ch.text)).usableForStory
            }
            cleanAnchorTotal += cleanAnchors.size
            cleanAnchorsByBook[b] = if (cleanAnchors.size >= 2) cleanAnchors else b.anchors
        }

        val rng = Random(42)
        val crossGenrePool = books.associateWith { b -> books.filter { o -> o.title != b.title && o.genre != b.genre } }
        val recorder = RecordingAnalyzer(model)
        val store = InMemoryBookStore()
        val validator = V9CognitiveChapterValidator(analyzer = recorder, memoryStore = store, qualityGate = qualityGate)
        val stitcher = V9SurgicalChapterStitcher()

        val singleOverall = ConfusionCounters()
        val singleByCategory = LinkedHashMap<String, ConfusionCounters>()
        val singleSpliceLoc = SpliceLocalizationTracker()
        val branchStats = BranchSuspensionTracker()
        val singleErrors = ArrayList<ErrorRecord>()

        val hybridOverall = ConfusionCounters()
        val hybridByCategory = LinkedHashMap<String, ConfusionCounters>()
        val hybridErrors = ArrayList<ErrorRecord>()
        var pairedClean = 0
        var cleanConfGen = 0
        var cleanConfWrong = 0
        var cleanUndecided = 0
        var pairedWrong = 0
        var wrongConfWrong = 0
        var wrongConfGen = 0
        var wrongUndecided = 0
        var pairedSplice = 0
        var spliceConfWrong = 0
        var spliceConfGen = 0
        var spliceUndecided = 0
        var pairedSoup = 0
        var soupConfWrong = 0
        var soupConfGen = 0
        var soupUndecided = 0
        var fpRescued = 0
        var fnRescued = 0

        // Surgical Stitching ±5 offset + index drift metrics
        var spliceAttempts = 0
        var spliceAligned = 0
        var spliceRecovered = 0
        var spliceRejected = 0
        var spliceNotTriggered = 0
        var vipSoupAttempts = 0
        var vipSoupAligned = 0
        var vipSoupRecovered = 0
        var vipSoupRejected = 0
        var vipSoupNotTriggered = 0
        var seamVerified = 0
        var seamPassed = 0
        var mirrorRejectChecked = 0
        var mirrorRejectPassed = 0
        var outOfWindowChecked = 0
        var outOfWindowPassed = 0
        var driftWithin5Total = 0
        var driftWithin5FalseKills = 0
        var driftWithin5ConfGen = 0
        var driftBeyond5Total = 0
        var driftBeyond5FalseKills = 0
        var driftBeyond5Undecided = 0

        fun singleCat(cat: String): ConfusionCounters = singleByCategory.getOrPut(cat) { ConfusionCounters() }
        fun hybridCat(cat: String): ConfusionCounters = hybridByCategory.getOrPut(cat) { ConfusionCounters() }

        var altBookCount = 0

        books.forEachIndexed { bIdx, b ->
            val anchors = cleanAnchorsByBook.getValue(b).take(12)
            val anchorInputs = anchors.map { V8ChapterInput(it.index, it.title, it.text) }
            val tailSlice = b.tail.takeLast(minOf(8, b.tail.size))

            val anchorIdxMax = anchors.maxOfOrNull { it.index } ?: 0
            val tailMin = tailSlice.minOfOrNull { it.index } ?: (anchorIdxMax + 1)
            val offsetShift = if (tailMin <= anchorIdxMax) (anchorIdxMax + 100) else 0
            val cleanTailInputs = tailSlice.mapIndexed { idx, t ->
                val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index
                V8ChapterInput(mappedIdx, t.title, t.text)
            }
            val cleanMarkable = cleanTailInputs.map { it.index }.toSet()
            val contextIdx = anchorInputs.map { it.index }.toSet()

            // A1. Clean wide-span tail
            recorder.clearRunRecords()
            val cleanCognitive = validator.validateCognitive(
                V8SourceRunRequest(
                    title = b.title,
                    author = b.author,
                    sourceKey = "v9-ws-clean-$bIdx",
                    chapters = anchorInputs + cleanTailInputs,
                    markableChapterIndexes = cleanMarkable,
                    contextChapterIndexes = contextIdx
                )
            )
            val cleanMarksByIdx = cleanCognitive.runResult.marks.associateBy { it.chapterIndex }
            cleanTailInputs.forEachIndexed { idx, ch ->
                val mark = cleanMarksByIdx[ch.index]
                val diag = cleanCognitive.diagnosticsByChapterIndex[ch.index]
                val head = recorder.consumeForChapter(ch)
                val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                branchStats.recordCleanMark(ch.index, mark, cleanCognitive.runResult.needsFutureContextIndexes)
                if (state != V8ChapterMarkState.NON_STORY) {
                    val predWrong = state == V8ChapterMarkState.WRONG
                    singleOverall.record(expectedWrong = false, predWrong = predWrong, state = state)
                    singleCat("widespan_clean_tail").record(expectedWrong = false, predWrong = predWrong, state = state)
                    if (predWrong) {
                        singleErrors.add(
                            buildErrorRecord(
                                suite = SUITE_WIDESPAN_40,
                                bookTitle = b.title,
                                genre = b.genre,
                                source = b.source,
                                category = "widespan_clean_tail",
                                chapter = ch,
                                expectedLabel = "NORMAL",
                                expectedWrong = false,
                                mark = mark,
                                diag = diag,
                                head = head
                            )
                        )
                    }
                }
            }

            // A2. Corrupted wide-span tail (clean prefix + whole foreign + mid-splice + VIP soup)
            val donorPool = crossGenrePool.getValue(b).ifEmpty { books.filter { it.title != b.title } }
            val badCount = minOf(4, maxOf(2, tailSlice.size / 2))
            val badStart = (tailSlice.size - badCount).coerceAtLeast(0)
            val splicePos = badStart + 1.coerceAtMost(badCount - 1)
            val soupPos = if (badCount >= 3) badStart + 2 else -1

            data class BadTailSpec(
                val origTail: CorpusChapter,
                val mappedIdx: Int,
                val category: String,
                val expectedWrong: Boolean,
                val trueCutPara: Int? = null,
                val text: String
            )

            val badSpecs = tailSlice.mapIndexed { idx, t ->
                val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index
                if (idx >= badStart && donorPool.isNotEmpty()) {
                    val donorBookA = donorPool[(bIdx + idx) % donorPool.size]
                    val donorBookB = donorPool[(bIdx + idx + 1) % donorPool.size]
                    val donorChA = pickLongChapter(donorBookA, rng)
                    val donorChB = pickLongChapter(donorBookB, rng)
                    when (idx) {
                        splicePos -> {
                            val spliced = buildParagraphAlignedSplice(t.text, donorChA.text, fraction = 0.50)
                            BadTailSpec(t, mappedIdx, "widespan_mid_splice", true, spliced.trueCutPara, spliced.text)
                        }
                        soupPos -> {
                            val soup = buildFragmentSoupChapter(t.text, donorChA.text, donorChB.text, rng)
                            BadTailSpec(t, mappedIdx, "widespan_vip_soup", true, null, soup)
                        }
                        else -> {
                            BadTailSpec(t, mappedIdx, "widespan_whole_foreign", true, null, donorChA.text)
                        }
                    }
                } else {
                    BadTailSpec(t, mappedIdx, "widespan_clean_prefix", false, null, t.text)
                }
            }

            val badTailInputs = badSpecs.map { V8ChapterInput(it.mappedIdx, it.origTail.title, it.text) }
            recorder.clearRunRecords()
            val badCognitive = validator.validateCognitive(
                V8SourceRunRequest(
                    title = b.title,
                    author = b.author,
                    sourceKey = "v9-ws-bad-$bIdx",
                    chapters = anchorInputs + badTailInputs,
                    markableChapterIndexes = cleanMarkable,
                    contextChapterIndexes = contextIdx
                )
            )
            val badMarksByIdx = badCognitive.runResult.marks.associateBy { it.chapterIndex }
            badSpecs.forEachIndexed { idx, spec ->
                val ch = badTailInputs[idx]
                val mark = badMarksByIdx[ch.index]
                val diag = badCognitive.diagnosticsByChapterIndex[ch.index]
                val head = recorder.consumeForChapter(ch)
                val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                if (!spec.expectedWrong && state == V8ChapterMarkState.NON_STORY) {
                    singleCat(spec.category).recordNonStory()
                    singleOverall.recordNonStory()
                } else {
                    val predWrong = state == V8ChapterMarkState.WRONG
                    singleOverall.record(spec.expectedWrong, predWrong, state)
                    singleCat(spec.category).record(spec.expectedWrong, predWrong, state)
                    if (spec.trueCutPara != null) {
                        singleSpliceLoc.record(
                            detectedWrong = predWrong,
                            predCutPara = diag?.cutParaIndex ?: head?.cutParaIndex,
                            trueCutPara = spec.trueCutPara,
                            paragraphs = splitCleanParagraphsForChapter(ch)
                        )
                    }
                    if (spec.expectedWrong != predWrong) {
                        singleErrors.add(
                            buildErrorRecord(
                                suite = SUITE_WIDESPAN_40,
                                bookTitle = b.title,
                                genre = b.genre,
                                source = b.source,
                                category = spec.category,
                                chapter = ch,
                                expectedLabel = if (spec.expectedWrong) "WRONG" else "NORMAL",
                                expectedWrong = spec.expectedWrong,
                                mark = mark,
                                diag = diag,
                                head = head
                            )
                        )
                    }
                }
            }

            // B & C. Cross-Source Consensus + Surgical Stitching (±5 offset) across non-mirror alt-source books
            val primaryHost = V8CrossSourceVerifier.normalizeHost(b.sourceUrl)
            val altHost = V8CrossSourceVerifier.normalizeHost(b.altSourceUrl.orEmpty())
            val hasValidAlt = !b.altSourceName.isNullOrBlank() &&
                b.altChapters.isNotEmpty() &&
                primaryHost.isNotBlank() &&
                altHost.isNotBlank() &&
                !V8CrossSourceVerifier.areLikelyMirrorSources(
                    primaryHost = primaryHost,
                    altHost = b.altSourceUrl.orEmpty(),
                    primarySourceName = b.source,
                    altSourceName = b.altSourceName.orEmpty()
                )
            if (!hasValidAlt) return@forEachIndexed
            altBookCount++

            val cleanBodies = anchors.map { it.text.trim().take(2_500) }.filter { it.length >= 200 }
            val bookSalient = if (cleanBodies.size >= 2) {
                V8SalientNgramProfile.build(cleanBodies).takeIf { it.reliable }
            } else {
                null
            }
            val memStyleIn = cleanCognitive.memorySnapshot.memStyle
            val memPlotIn = cleanCognitive.memorySnapshot.memPlot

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

            val badSpecByOrigIdx = badSpecs.associateBy { it.origTail.index }

            tailSlice.forEachIndexed { idx, t ->
                b.altChapters.firstOrNull { it.index == t.index } ?: return@forEachIndexed
                val mappedIdx = if (offsetShift > 0) offsetShift + idx else t.index
                val primaryOrd = chapterNormalizer.normalize(t.title).ordinal
                val prevTail = if (idx > 0) tailSlice[idx - 1].text.takeLast(600) else anchors.lastOrNull()?.text?.takeLast(600)
                val nextHead = if (idx + 1 < tailSlice.size) tailSlice[idx + 1].text.take(600) else null

                fun runSingleWrong(tag: String, text: String): Pair<Boolean, V8ChapterMarkResult?> {
                    val existing = badSpecByOrigIdx[t.index]
                    if (existing != null && existing.text == text) {
                        val m = badMarksByIdx[mappedIdx]
                        return (m?.state == V8ChapterMarkState.WRONG) to m
                    }
                    recorder.clearRunRecords()
                    val res = validator.validate(
                        V8SourceRunRequest(
                            title = b.title,
                            author = b.author,
                            sourceKey = "v9-ws-cs-$tag-$bIdx-$idx",
                            chapters = anchorInputs + listOf(V8ChapterInput(mappedIdx, t.title, text)),
                            markableChapterIndexes = setOf(mappedIdx),
                            contextChapterIndexes = contextIdx
                        )
                    )
                    val m = res.marks.firstOrNull { it.chapterIndex == mappedIdx }
                    return (m?.state == V8ChapterMarkState.WRONG) to m
                }

                // 1) Paired clean tail
                val cleanSingleWrong = cleanMarksByIdx[mappedIdx]?.state == V8ChapterMarkState.WRONG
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
                    V8CrossSourceVerdict.UNDECIDED -> cleanUndecided++
                }
                val hybridCleanWrong = resolveHybridWrong(csClean.verdict, cleanSingleWrong)
                hybridOverall.record(expectedWrong = false, predWrong = hybridCleanWrong, state = if (hybridCleanWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                hybridCat("paired_clean").record(expectedWrong = false, predWrong = hybridCleanWrong, state = if (hybridCleanWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                if (hybridCleanWrong) {
                    hybridErrors.add(
                        ErrorRecord(
                            suite = SUITE_WIDESPAN_40,
                            bookTitle = b.title,
                            genre = b.genre,
                            source = b.source,
                            category = "hybrid_paired_clean",
                            chapterIndex = t.index,
                            chapterTitle = t.title,
                            chapterLengthChars = t.text.length,
                            expectedLabel = "NORMAL",
                            expectedWrong = false,
                            predictedState = "WRONG",
                            branchState = cleanMarksByIdx[mappedIdx]?.state?.name ?: "UNKNOWN",
                            reason = "cs=${csClean.verdict}(${csClean.reason});single=$cleanSingleWrong",
                            soupProb = null,
                            cutParaIndex = null,
                            cutProb = null,
                            maxParaContamProb = null,
                            tttImmuneRejected = null,
                            chapterProbs = null,
                            styleMatch = null,
                            meanRBook = null,
                            meanRLocal = null,
                            meanRSink = null,
                            usedFullResolution = null
                        )
                    )
                }

                // Zero false-kill index-drift checks on clean primary chapter
                val simulatedDelta = OFFSET_DELTAS[(bIdx + idx) % OFFSET_DELTAS.size]
                val shiftedCandidates = buildOffsetCandidatesWithDecoys(
                    primaryChapter = t,
                    primaryOrd = primaryOrd,
                    altChapters = b.altChapters,
                    primarySourceUrl = b.sourceUrl,
                    primarySourceName = b.source,
                    altSourceUrl = b.altSourceUrl.orEmpty(),
                    altSourceName = b.altSourceName.orEmpty(),
                    simulatedDelta = simulatedDelta,
                    includeMirrorAndOutOfWindow = true
                )
                val driftInWinRes = V9CrossSourceVerifier.verify(
                    primaryHost = primaryHost,
                    primarySourceName = b.source,
                    primaryChapterIndex = primaryOrd ?: t.index,
                    primaryTitle = t.title,
                    primaryOrdinal = primaryOrd,
                    primaryContent = t.text,
                    alternateCandidates = shiftedCandidates,
                    analyzer = model,
                    bookSalientProfile = bookSalient,
                    primaryPrevTail = prevTail,
                    primaryNextHead = nextHead,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn
                )
                driftWithin5Total++
                if (driftInWinRes.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG) driftWithin5FalseKills++
                if (driftInWinRes.verdict == V8CrossSourceVerdict.CONFIRMED_GENUINE) driftWithin5ConfGen++

                val unalignedShiftDonor = donorPool.firstOrNull()?.let { pickLongChapter(it, rng) }
                if (unalignedShiftDonor != null) {
                    val unalignedParas = V9CognitiveChapterValidator.splitCleanParagraphs(unalignedShiftDonor.text)
                    val unalignedCand = listOf(
                        V9AlternateChapterCandidate(
                            sourceHost = b.altSourceUrl.orEmpty(),
                            chapterIndex = t.index,
                            chapterTitle = "第${t.index + 1}章 远方风云",
                            paragraphs = unalignedParas,
                            sourceName = b.altSourceName.orEmpty(),
                            chapterOrdinal = t.index + 1
                        )
                    )
                    val beyondWinRes = V9CrossSourceVerifier.verify(
                        primaryHost = primaryHost,
                        primarySourceName = b.source,
                        primaryChapterIndex = t.index,
                        primaryTitle = "第${t.index + 11}章 归程前奏",
                        primaryOrdinal = t.index + 11,
                        primaryContent = t.text,
                        alternateCandidates = unalignedCand,
                        analyzer = model,
                        bookSalientProfile = bookSalient,
                        primaryPrevTail = prevTail,
                        primaryNextHead = nextHead,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    driftBeyond5Total++
                    if (beyondWinRes.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG) driftBeyond5FalseKills++
                    if (beyondWinRes.verdict == V8CrossSourceVerdict.UNDECIDED) driftBeyond5Undecided++
                }

                if (donorPool.isEmpty()) return@forEachIndexed
                val csDonorBookA = donorPool[(bIdx + idx) % donorPool.size]
                val csDonorBookB = donorPool[(bIdx + idx + 1) % donorPool.size]
                val csDonorChA = pickLongChapter(csDonorBookA, rng)
                val csDonorChB = pickLongChapter(csDonorBookB, rng)

                // 2) Paired whole wrong
                val (singleWholeWrong, _) = runSingleWrong("whole", csDonorChA.text)
                val csWhole = V9CrossSourceVerifier.verify(
                    primaryHost = primaryHost,
                    primarySourceName = b.source,
                    primaryChapterIndex = t.index,
                    primaryTitle = t.title,
                    primaryOrdinal = primaryOrd,
                    primaryContent = csDonorChA.text,
                    alternateCandidates = allAltCandidates,
                    analyzer = model,
                    bookSalientProfile = bookSalient,
                    primaryPrevTail = prevTail,
                    primaryNextHead = nextHead,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn
                )
                pairedWrong++
                when (csWhole.verdict) {
                    V8CrossSourceVerdict.CONFIRMED_WRONG -> {
                        wrongConfWrong++
                        if (!singleWholeWrong) fnRescued++
                    }
                    V8CrossSourceVerdict.CONFIRMED_GENUINE -> wrongConfGen++
                    V8CrossSourceVerdict.UNDECIDED -> wrongUndecided++
                }
                val hybridWholeWrong = resolveHybridWrong(csWhole.verdict, singleWholeWrong)
                hybridOverall.record(expectedWrong = true, predWrong = hybridWholeWrong, state = if (hybridWholeWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                hybridCat("paired_whole_wrong").record(expectedWrong = true, predWrong = hybridWholeWrong, state = if (hybridWholeWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)

                // 3) Paired half-chapter splice + Surgical Stitching (±5 offset)
                val primaryParas = V9CognitiveChapterValidator.splitCleanParagraphs(t.text)
                val donorParasA = V9CognitiveChapterValidator.splitCleanParagraphs(csDonorChA.text)
                if (primaryParas.size >= 6 && donorParasA.size >= 2) {
                    val halfCutPara = (primaryParas.size / 2).coerceIn(3, primaryParas.size - 2)
                    val splicedParas = primaryParas.subList(0, halfCutPara) +
                        donorParasA.take(maxOf(2, primaryParas.size - halfCutPara))
                    val splicedText = splicedParas.joinToString("\n")
                    val (singleSpliceWrong, _) = runSingleWrong("splice", splicedText)

                    val spliceAnalysis = model.analyzeChapter(
                        prevTail = prevTail,
                        paragraphs = splicedParas,
                        nextHead = nextHead,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    val csSplice = V9CrossSourceVerifier.verify(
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
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    pairedSplice++
                    when (csSplice.verdict) {
                        V8CrossSourceVerdict.CONFIRMED_WRONG -> {
                            spliceConfWrong++
                            if (!singleSpliceWrong) fnRescued++
                        }
                        V8CrossSourceVerdict.CONFIRMED_GENUINE -> spliceConfGen++
                        V8CrossSourceVerdict.UNDECIDED -> spliceUndecided++
                    }
                    val hybridSpliceWrong = resolveHybridWrong(csSplice.verdict, singleSpliceWrong)
                    hybridOverall.record(expectedWrong = true, predWrong = hybridSpliceWrong, state = if (hybridSpliceWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                    hybridCat("paired_mid_splice").record(expectedWrong = true, predWrong = hybridSpliceWrong, state = if (hybridSpliceWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)

                    // Surgical stitching with REAL V9 signals (zero oracle fallback) under ±5 offset
                    spliceAttempts++
                    val csSpliceOffset = V9CrossSourceVerifier.verify(
                        primaryHost = primaryHost,
                        primarySourceName = b.source,
                        primaryChapterIndex = primaryOrd ?: t.index,
                        primaryTitle = t.title,
                        primaryOrdinal = primaryOrd,
                        primaryContent = splicedText,
                        alternateCandidates = shiftedCandidates,
                        analyzer = model,
                        primaryAnalysis = spliceAnalysis,
                        bookSalientProfile = bookSalient,
                        primaryPrevTail = prevTail,
                        primaryNextHead = nextHead,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    val triggeredByHybrid = hybridSpliceWrong ||
                        csSpliceOffset.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG ||
                        V9CognitiveChapterValidator.isCutTriggeringMidSplice(spliceAnalysis, model.thresholds) ||
                        spliceAnalysis.paraContamProbs.any { it >= model.thresholds.paraContamThreshold } ||
                        spliceAnalysis.soupProb >= model.thresholds.soupProbThreshold

                    if (!triggeredByHybrid) {
                        spliceNotTriggered++
                    } else {
                        val effectiveBranchState = if (singleSpliceWrong || csSpliceOffset.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG) {
                            V9BranchState.CIRCUIT_BROKEN
                        } else {
                            V9BranchState.MAIN
                        }
                        val plan = stitcher.planRepair(
                            paragraphs = splicedParas,
                            paraContamProbs = spliceAnalysis.paraContamProbs,
                            cutParaIndex = spliceAnalysis.cutParaIndex,
                            soupIndex = spliceAnalysis.soupProb,
                            chapterState = effectiveBranchState
                        )
                        if (plan.action == V9RepairAction.NONE) {
                            spliceNotTriggered++
                        } else {
                            val healthyPrefix = plan.healthyPrefixEndPara?.let { end ->
                                if (end in 1..splicedParas.size) splicedParas.subList(0, end) else emptyList()
                            }.orEmpty()
                            val alignOrd = primaryOrd ?: t.index
                            val anchorMatch = stitcher.alignAlternateChapter(
                                healthyPrefixParagraphs = healthyPrefix,
                                primaryTitle = t.title,
                                primaryOrdinal = alignOrd,
                                candidateChapters = shiftedCandidates,
                                primaryHost = b.sourceUrl,
                                primarySourceName = b.source
                            )
                            if (anchorMatch != null) {
                                spliceAligned++
                                mirrorRejectChecked++
                                if (!V8CrossSourceVerifier.areLikelyMirrorSources(
                                        primaryHost = b.sourceUrl,
                                        altHost = anchorMatch.candidateChapter.sourceHost,
                                        primarySourceName = b.source,
                                        altSourceName = anchorMatch.candidateChapter.sourceName
                                    )
                                ) {
                                    mirrorRejectPassed++
                                }
                                outOfWindowChecked++
                                if (abs(anchorMatch.candidateChapter.chapterIndex - alignOrd) <= 5) {
                                    outOfWindowPassed++
                                }
                            }
                            val stitchResult = stitcher.stitchAndVerify(
                                primaryParagraphs = splicedParas,
                                repairPlan = plan,
                                alternateParagraphs = anchorMatch?.candidateChapter?.paragraphs.orEmpty(),
                                anchorMatch = anchorMatch,
                                seamVerifier = { seamWindowParas ->
                                    seamVerified++
                                    runNeuralSeamVerifier(model, seamWindowParas, memStyleIn, memPlotIn) { passed ->
                                        if (passed) seamPassed++
                                    }
                                }
                            )
                            when (stitchResult.status) {
                                V9StitchStatus.SUFFIX_GRAFTED,
                                V9StitchStatus.REPLACED_WHOLE_CHAPTER -> spliceRecovered++
                                V9StitchStatus.REJECTED -> spliceRejected++
                                V9StitchStatus.NOT_NEEDED -> spliceNotTriggered++
                            }
                        }
                    }
                }

                // 4) Paired VIP sentence soup + Surgical Stitching (±5 offset)
                val soupText = buildFragmentSoupChapter(t.text, csDonorChA.text, csDonorChB.text, rng)
                val soupParas = V9CognitiveChapterValidator.splitCleanParagraphs(soupText)
                if (soupParas.size >= 4) {
                    val (singleSoupWrong, _) = runSingleWrong("soup", soupText)
                    val soupAnalysis = model.analyzeChapter(
                        prevTail = prevTail,
                        paragraphs = soupParas,
                        nextHead = nextHead,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    val csSoup = V9CrossSourceVerifier.verify(
                        primaryHost = primaryHost,
                        primarySourceName = b.source,
                        primaryChapterIndex = t.index,
                        primaryTitle = t.title,
                        primaryOrdinal = primaryOrd,
                        primaryContent = soupText,
                        alternateCandidates = allAltCandidates,
                        analyzer = model,
                        primaryAnalysis = soupAnalysis,
                        bookSalientProfile = bookSalient,
                        primaryPrevTail = prevTail,
                        primaryNextHead = nextHead,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    pairedSoup++
                    when (csSoup.verdict) {
                        V8CrossSourceVerdict.CONFIRMED_WRONG -> {
                            soupConfWrong++
                            if (!singleSoupWrong) fnRescued++
                        }
                        V8CrossSourceVerdict.CONFIRMED_GENUINE -> soupConfGen++
                        V8CrossSourceVerdict.UNDECIDED -> soupUndecided++
                    }
                    val hybridSoupWrong = resolveHybridWrong(csSoup.verdict, singleSoupWrong)
                    hybridOverall.record(expectedWrong = true, predWrong = hybridSoupWrong, state = if (hybridSoupWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)
                    hybridCat("paired_vip_soup").record(expectedWrong = true, predWrong = hybridSoupWrong, state = if (hybridSoupWrong) V8ChapterMarkState.WRONG else V8ChapterMarkState.NORMAL)

                    vipSoupAttempts++
                    val csSoupOffset = V9CrossSourceVerifier.verify(
                        primaryHost = primaryHost,
                        primarySourceName = b.source,
                        primaryChapterIndex = primaryOrd ?: t.index,
                        primaryTitle = t.title,
                        primaryOrdinal = primaryOrd,
                        primaryContent = soupText,
                        alternateCandidates = shiftedCandidates,
                        analyzer = model,
                        primaryAnalysis = soupAnalysis,
                        bookSalientProfile = bookSalient,
                        primaryPrevTail = prevTail,
                        primaryNextHead = nextHead,
                        memStyleIn = memStyleIn,
                        memPlotIn = memPlotIn
                    )
                    val soupTriggered = hybridSoupWrong ||
                        csSoupOffset.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG ||
                        soupAnalysis.soupProb >= model.thresholds.soupProbThreshold ||
                        soupAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP] >= model.thresholds.soupProbThreshold ||
                        V9CognitiveChapterValidator.isCutTriggeringMidSplice(soupAnalysis, model.thresholds)

                    if (!soupTriggered) {
                        vipSoupNotTriggered++
                    } else {
                        val effectiveBranchState = if (singleSoupWrong || csSoupOffset.verdict == V8CrossSourceVerdict.CONFIRMED_WRONG) {
                            V9BranchState.CIRCUIT_BROKEN
                        } else {
                            V9BranchState.MAIN
                        }
                        val plan = stitcher.planRepair(
                            paragraphs = soupParas,
                            paraContamProbs = soupAnalysis.paraContamProbs,
                            cutParaIndex = soupAnalysis.cutParaIndex,
                            soupIndex = maxOf(
                                soupAnalysis.soupProb,
                                soupAnalysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
                            ),
                            chapterState = effectiveBranchState
                        )
                        if (plan.action == V9RepairAction.NONE) {
                            vipSoupNotTriggered++
                        } else {
                            val healthyPrefix = plan.healthyPrefixEndPara?.let { end ->
                                if (end in 1..soupParas.size) soupParas.subList(0, end) else emptyList()
                            }.orEmpty()
                            val alignOrd = primaryOrd ?: t.index
                            val anchorMatch = stitcher.alignAlternateChapter(
                                healthyPrefixParagraphs = healthyPrefix,
                                primaryTitle = t.title,
                                primaryOrdinal = alignOrd,
                                candidateChapters = shiftedCandidates,
                                primaryHost = b.sourceUrl,
                                primarySourceName = b.source
                            )
                            if (anchorMatch != null) {
                                vipSoupAligned++
                            }
                            val stitchResult = stitcher.stitchAndVerify(
                                primaryParagraphs = soupParas,
                                repairPlan = plan,
                                alternateParagraphs = anchorMatch?.candidateChapter?.paragraphs.orEmpty(),
                                anchorMatch = anchorMatch,
                                seamVerifier = { seamWindowParas ->
                                    seamVerified++
                                    runNeuralSeamVerifier(model, seamWindowParas, memStyleIn, memPlotIn) { passed ->
                                        if (passed) seamPassed++
                                    }
                                }
                            )
                            when (stitchResult.status) {
                                V9StitchStatus.SUFFIX_GRAFTED,
                                V9StitchStatus.REPLACED_WHOLE_CHAPTER -> vipSoupRecovered++
                                V9StitchStatus.REJECTED -> vipSoupRejected++
                                V9StitchStatus.NOT_NEEDED -> vipSoupNotTriggered++
                            }
                        }
                    }
                }
            }
        }

        val elapsedMs = System.currentTimeMillis() - startedMs
        val latStats = computeLatencyStats(recorder.allLatenciesMs)
        val totalStitchAttempts = spliceAttempts + vipSoupAttempts
        val totalStitchRecovered = spliceRecovered + vipSoupRecovered

        println(
            String.format(
                Locale.ROOT,
                "V9_EVAL_WIDESPAN40 books=%d altBooks=%d singleF1=%.4f singleFPR=%.4f hybridF1=%.4f hybridFPR=%.4f stitchRecovery=%.4f(%d/%d) seamPass=%.4f(%d/%d) driftFalseKills=%d/%d",
                books.size, altBookCount,
                singleOverall.f1, singleOverall.fpr,
                hybridOverall.f1, hybridOverall.fpr,
                rate(totalStitchRecovered, totalStitchAttempts), totalStitchRecovered, totalStitchAttempts,
                rate(seamPassed, seamVerified), seamPassed, seamVerified,
                driftWithin5FalseKills + driftBeyond5FalseKills, driftWithin5Total + driftBeyond5Total
            )
        )

        return JsonObject().apply {
            addProperty("suite", SUITE_WIDESPAN_40)
            addProperty("corpusPath", corpusFile.absolutePath)
            addProperty("booksEvaluated", books.size)
            addProperty("altSourceBooksEvaluated", altBookCount)
            addProperty("elapsedMs", elapsedMs)
            add("frontQualityGate", JsonObject().apply {
                addProperty("totalFront", totalFront)
                addProperty("excludedNonStory", excludedFront)
                addProperty("totalAnchors", totalAnchors)
                addProperty("cleanAnchors", cleanAnchorTotal)
            })
            add("singleSource", JsonObject().apply {
                add("overall", singleOverall.toJson())
                add("byArchetype", mapToJsonObject(singleByCategory) { it.toJson() })
                add("spliceLocalization", singleSpliceLoc.toJson())
                add("longSpanBranchSuspension", branchStats.toJson())
                addProperty("errorCount", singleErrors.size)
                add("errors", gson.toJsonTree(singleErrors))
            })
            add("hybridCrossSource", JsonObject().apply {
                add("overall", hybridOverall.toJson())
                add("byCategory", mapToJsonObject(hybridByCategory) { it.toJson() })
                add("consensus", JsonObject().apply {
                    addProperty("pairedClean", pairedClean)
                    addProperty("cleanConfirmedGenuine", cleanConfGen)
                    addProperty("cleanConfirmedWrong", cleanConfWrong)
                    addProperty("cleanUndecided", cleanUndecided)
                    addProperty("pairedWholeWrong", pairedWrong)
                    addProperty("wholeConfirmedWrong", wrongConfWrong)
                    addProperty("wholeConfirmedGenuine", wrongConfGen)
                    addProperty("wholeUndecided", wrongUndecided)
                    addProperty("pairedSplice", pairedSplice)
                    addProperty("spliceConfirmedWrong", spliceConfWrong)
                    addProperty("spliceConfirmedGenuine", spliceConfGen)
                    addProperty("spliceUndecided", spliceUndecided)
                    addProperty("pairedSoup", pairedSoup)
                    addProperty("soupConfirmedWrong", soupConfWrong)
                    addProperty("soupConfirmedGenuine", soupConfGen)
                    addProperty("soupUndecided", soupUndecided)
                    addProperty("fpRescued", fpRescued)
                    addProperty("fnRescued", fnRescued)
                })
                addProperty("errorCount", hybridErrors.size)
                add("errors", gson.toJsonTree(hybridErrors))
            })
            add("surgicalStitchingPlusMinus5", JsonObject().apply {
                addProperty("spliceAttempts", spliceAttempts)
                addProperty("spliceAligned", spliceAligned)
                addProperty("spliceRecovered", spliceRecovered)
                addProperty("spliceRejected", spliceRejected)
                addProperty("spliceNotTriggered", spliceNotTriggered)
                addProperty("spliceRecoveryRate", rate(spliceRecovered, spliceAttempts))
                addProperty("vipSoupAttempts", vipSoupAttempts)
                addProperty("vipSoupAligned", vipSoupAligned)
                addProperty("vipSoupRecovered", vipSoupRecovered)
                addProperty("vipSoupRejected", vipSoupRejected)
                addProperty("vipSoupNotTriggered", vipSoupNotTriggered)
                addProperty("vipSoupRecoveryRate", rate(vipSoupRecovered, vipSoupAttempts))
                addProperty("overallAttempts", totalStitchAttempts)
                addProperty("overallRecovered", totalStitchRecovered)
                addProperty("overallRecoveryRate", rate(totalStitchRecovered, totalStitchAttempts))
                addProperty("seamVerified", seamVerified)
                addProperty("seamPassed", seamPassed)
                addProperty("seamPassRate", rate(seamPassed, seamVerified))
                addProperty("mirrorRejectChecked", mirrorRejectChecked)
                addProperty("mirrorRejectPassed", mirrorRejectPassed)
                addProperty("outOfWindowChecked", outOfWindowChecked)
                addProperty("outOfWindowPassed", outOfWindowPassed)
                add("indexDriftZeroFalseKillCheck", JsonObject().apply {
                    addProperty("within5CleanTotal", driftWithin5Total)
                    addProperty("within5FalseKills", driftWithin5FalseKills)
                    addProperty("within5ConfirmedGenuine", driftWithin5ConfGen)
                    addProperty("beyond5UnalignedTotal", driftBeyond5Total)
                    addProperty("beyond5FalseKills", driftBeyond5FalseKills)
                    addProperty("beyond5Undecided", driftBeyond5Undecided)
                    addProperty("totalFalseKills", driftWithin5FalseKills + driftBeyond5FalseKills)
                })
            })
            add("latencyMsPerChapter", latStats.toJson())
        }
    }

    private fun evaluateLivePirate(
        kouwenFile: File,
        samplesFile: File,
        model: V9NovelGuardModel
    ): JsonObject {
        val startedMs = System.currentTimeMillis()
        val recorder = RecordingAnalyzer(model)
        val store = InMemoryBookStore()
        val validator = V9CognitiveChapterValidator(analyzer = recorder, memoryStore = store, qualityGate = qualityGate)

        // 1. Kouwen real full tail evaluation
        val kouwen = gson.fromJson(kouwenFile.readText(Charsets.UTF_8), KouwenTailFile::class.java)
        val kouwenTargets = kouwen.chapters.map { it.index }.filter { it >= 2825 }.sorted()
        val kouwenRefSet = kouwen.refIndexes.toSet()
        val kouwenByIdx = kouwen.chapters.associateBy { it.index }

        recorder.clearRunRecords()
        val kouwenRun = validator.validateCognitive(
            V8SourceRunRequest(
                title = kouwen.title,
                author = kouwen.author,
                sourceKey = kouwen.source.ifBlank { "xbotaodz" },
                chapters = kouwen.chapters.map { V8ChapterInput(it.index, it.title, it.text) },
                markableChapterIndexes = kouwenTargets.toSet(),
                contextChapterIndexes = kouwenRefSet
            )
        )
        val kwMarksByIdx = kouwenRun.runResult.marks.associateBy { it.chapterIndex }
        val kwCounters = ConfusionCounters()
        val kwStrictWrongCounters = ConfusionCounters()
        val kwErrors = ArrayList<ErrorRecord>()
        var kwNonStoryTotal = 0
        var kwNonStoryExact = 0
        var kwFnShort1500 = 0
        var kwFnMidGe1500 = 0
        var kwSoupChapters = 0
        var kwSoupCutPredicted = 0
        var kwSoupTriggered = 0
        val kwCutParaIndexes = ArrayList<Int>()
        val kwSoupProbs = ArrayList<Double>()
        val sidePovJson = JsonObject()

        for (idx in kouwenTargets) {
            val stored = kouwenByIdx.getValue(idx)
            val ch = V8ChapterInput(stored.index, stored.title, stored.text)
            val mark = kwMarksByIdx[idx]
            val diag = kouwenRun.diagnosticsByChapterIndex[idx]
            val head = recorder.consumeForChapter(ch)
            val expected = expectedKouwenLabel(idx)
            val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE

            if (idx in setOf(2948, 2950, 2951)) {
                sidePovJson.add(idx.toString(), JsonObject().apply {
                    addProperty("title", stored.title)
                    addProperty("state", state.name)
                    addProperty("branchState", diag?.branchState?.name ?: "UNKNOWN")
                    addProperty("reasons", mark?.reasons?.joinToString("|").orEmpty())
                })
            }

            when (expected) {
                "NON_STORY" -> {
                    kwNonStoryTotal++
                    if (state == V8ChapterMarkState.NON_STORY) kwNonStoryExact++
                    kwCounters.recordNonStory()
                    kwStrictWrongCounters.recordNonStory()
                }
                "NORMAL" -> {
                    val predV8Parity = state == V8ChapterMarkState.WRONG || state == V8ChapterMarkState.BAD_EXTRACTION
                    val predStrict = state == V8ChapterMarkState.WRONG
                    kwCounters.record(expectedWrong = false, predWrong = predV8Parity, state = state)
                    kwStrictWrongCounters.record(expectedWrong = false, predWrong = predStrict, state = state)
                    if (predV8Parity) {
                        kwErrors.add(
                            buildErrorRecord(
                                suite = "kouwen_real_full_tail",
                                bookTitle = kouwen.title,
                                genre = "xianxia",
                                source = kouwen.source,
                                category = "kouwen_clean",
                                chapter = ch,
                                expectedLabel = expected,
                                expectedWrong = false,
                                mark = mark,
                                diag = diag,
                                head = head
                            )
                        )
                    }
                }
                "WRONG" -> {
                    val predV8Parity = state == V8ChapterMarkState.WRONG || state == V8ChapterMarkState.BAD_EXTRACTION
                    val predStrict = state == V8ChapterMarkState.WRONG
                    kwCounters.record(expectedWrong = true, predWrong = predV8Parity, state = state)
                    kwStrictWrongCounters.record(expectedWrong = true, predWrong = predStrict, state = state)
                    if (!predV8Parity) {
                        if (stored.text.length < 1500) kwFnShort1500++ else kwFnMidGe1500++
                        kwErrors.add(
                            buildErrorRecord(
                                suite = "kouwen_real_full_tail",
                                bookTitle = kouwen.title,
                                genre = "xianxia",
                                source = kouwen.source,
                                category = "kouwen_wrong",
                                chapter = ch,
                                expectedLabel = expected,
                                expectedWrong = true,
                                mark = mark,
                                diag = diag,
                                head = head
                            )
                        )
                    }
                    if (idx !in setOf(2851, 2900)) {
                        kwSoupChapters++
                        val cutPara = diag?.cutParaIndex ?: head?.cutParaIndex
                        val soupP = (diag?.soupProb ?: head?.soupProb ?: 0f).toDouble()
                        kwSoupProbs.add(soupP)
                        if (soupP >= model.thresholds.soupProbThreshold) kwSoupTriggered++
                        if (cutPara != null) {
                            kwSoupCutPredicted++
                            kwCutParaIndexes.add(cutPara)
                        }
                    }
                }
            }
        }

        // Simulate full 2986-chapter tail-boundary search session with V9 marks
        val paddedChapters = (0 until kouwen.totalToc.coerceAtLeast(2986)).map { idx ->
            V8ValidationChapter(idx, kouwenByIdx[idx]?.title ?: "第${idx + 1}章")
        }
        val tailSession = V8TailBoundarySearchSession(chapters = paddedChapters, batchSize = 16)
        val simLengths = paddedChapters.associate { ch -> ch.index to (kouwenByIdx[ch.index]?.text?.length ?: 4140) }
        tailSession.recordChapterLengths(simLengths, referenceMedianLength = 4140)
        while (true) {
            val batch = tailSession.nextBatch() ?: break
            val batchMarks = batch.targetIndexes.map { idx ->
                kwMarksByIdx[idx] ?: V8ChapterMarkResult(
                    chapterIndex = idx,
                    chapterTitle = paddedChapters[idx].title,
                    state = V8ChapterMarkState.NORMAL,
                    confidence = 0.99,
                    qualityType = null,
                    suggestionState = null,
                    action = null,
                    reasons = listOf("sim_clean_prefix")
                )
            }
            tailSession.acceptBatch(batch.targetIndexes, batchMarks)
        }
        val stabilized = V8TailBoundarySelector.stabilize(tailSession.mergedPlanningMarks)
        val firstBadTail = V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized)
        val afterSuffix = V8TailBoundarySelector.extrapolateBadTailSuffix(paddedChapters, stabilized, firstBadTail)
        val afterBlocks = V8TailBoundarySelector.extrapolateInteriorBadBlocks(paddedChapters, afterSuffix)
        val block2840To2931 = (2840..2931).count { idx ->
            idx != 2842 && afterBlocks.firstOrNull { it.chapterIndex == idx }?.state in setOf(
                V8ChapterMarkState.WRONG,
                V8ChapterMarkState.BAD_EXTRACTION
            )
        }
        val clean2932To2978 = (2932..2978).count { idx ->
            afterBlocks.firstOrNull { it.chapterIndex == idx }?.state !in setOf(
                V8ChapterMarkState.WRONG,
                V8ChapterMarkState.BAD_EXTRACTION
            )
        }
        val tail2979To2985 = (2979..2985).count { idx ->
            afterBlocks.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
        }

        // 2. Real pirate samples evaluation
        val samplesBundle = gson.fromJson(samplesFile.readText(Charsets.UTF_8), PirateSamplesBundle::class.java)
        val sampleCounters = ConfusionCounters()
        val samplePerBook = JsonObject()
        val sampleErrors = ArrayList<ErrorRecord>()

        val allSampleBooks = samplesBundle.controls.map { "control" to it } +
            samplesBundle.livePirateBooks.map { "live_pirate" to it }

        for ((groupLabel, book) in allSampleBooks) {
            if (book.chapters.size < 4) continue
            val sorted = book.chapters.sortedBy { it.index }
            val focusSet = book.focusIndexes.filter { idx -> sorted.any { it.index == idx } }.toSet()
            val targetSet = if (focusSet.isNotEmpty()) focusSet else setOf(sorted.last().index)
            val contextSet = sorted.filter { it.index !in targetSet }.map { it.index }.toSet()
            if (contextSet.isEmpty()) continue

            recorder.clearRunRecords()
            val run = validator.validateCognitive(
                V8SourceRunRequest(
                    title = book.bookName,
                    author = book.author,
                    sourceKey = "v9-live-${book.bookName}-${book.source}",
                    chapters = sorted.map { V8ChapterInput(it.index, it.title, it.text) },
                    markableChapterIndexes = targetSet,
                    contextChapterIndexes = contextSet
                )
            )
            val byIdx = run.runResult.marks.associateBy { it.chapterIndex }
            val chByIdx = sorted.associateBy { it.index }
            val bookCounter = ConfusionCounters()
            val markStates = JsonObject()

            for (idx in targetSet.sorted()) {
                val stored = chByIdx.getValue(idx)
                val ch = V8ChapterInput(stored.index, stored.title, stored.text)
                val mark = byIdx[idx]
                val diag = run.diagnosticsByChapterIndex[idx]
                val head = recorder.consumeForChapter(ch)
                val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                val expected = expectedRealPirateLabel(book.bookName, idx)
                markStates.addProperty(idx.toString(), "${state.name}(exp=$expected)")

                if (expected == "NON_STORY") {
                    bookCounter.recordNonStory()
                    sampleCounters.recordNonStory()
                    if (state == V8ChapterMarkState.WRONG) {
                        bookCounter.record(expectedWrong = false, predWrong = true, state = state)
                        sampleCounters.record(expectedWrong = false, predWrong = true, state = state)
                        sampleErrors.add(
                            buildErrorRecord(
                                suite = "real_pirate_samples",
                                bookTitle = book.bookName,
                                genre = book.genre,
                                source = book.source,
                                category = "${groupLabel}_non_story",
                                chapter = ch,
                                expectedLabel = expected,
                                expectedWrong = false,
                                mark = mark,
                                diag = diag,
                                head = head
                            )
                        )
                    }
                } else {
                    val expWrong = expected == "WRONG"
                    val predWrong = state == V8ChapterMarkState.WRONG
                    bookCounter.record(expectedWrong = expWrong, predWrong = predWrong, state = state)
                    sampleCounters.record(expectedWrong = expWrong, predWrong = predWrong, state = state)
                    if (expWrong != predWrong) {
                        sampleErrors.add(
                            buildErrorRecord(
                                suite = "real_pirate_samples",
                                bookTitle = book.bookName,
                                genre = book.genre,
                                source = book.source,
                                category = "${groupLabel}_${expected.lowercase(Locale.ROOT)}",
                                chapter = ch,
                                expectedLabel = expected,
                                expectedWrong = expWrong,
                                mark = mark,
                                diag = diag,
                                head = head
                            )
                        )
                    }
                }
            }

            samplePerBook.add(book.bookName, JsonObject().apply {
                addProperty("group", groupLabel)
                addProperty("source", book.source)
                addProperty("expectedLabel", book.expectedLabel)
                addProperty("contextCount", contextSet.size)
                addProperty("targetCount", targetSet.size)
                add("metrics", bookCounter.toJson())
                add("chapterStates", markStates)
            })
        }

        val combinedCounters = ConfusionCounters().apply {
            addFrom(kwCounters)
            addFrom(sampleCounters)
        }
        val combinedErrors = kwErrors + sampleErrors
        val elapsedMs = System.currentTimeMillis() - startedMs
        val latStats = computeLatencyStats(recorder.allLatenciesMs)

        println(
            String.format(
                Locale.ROOT,
                "V9_EVAL_LIVEPIRATE kouwenF1=%.4f(R=%.4f,FPR=%.4f) samplesF1=%.4f(R=%.4f,FPR=%.4f) overallF1=%.4f(P=%.4f,R=%.4f,FPR=%.4f) meanMs=%.2f",
                kwCounters.f1, kwCounters.recall, kwCounters.fpr,
                sampleCounters.f1, sampleCounters.recall, sampleCounters.fpr,
                combinedCounters.f1, combinedCounters.precision, combinedCounters.recall, combinedCounters.fpr,
                latStats.meanMs
            )
        )

        return JsonObject().apply {
            addProperty("suite", SUITE_LIVE_PIRATE)
            addProperty("kouwenPath", kouwenFile.absolutePath)
            addProperty("samplesPath", samplesFile.absolutePath)
            addProperty("elapsedMs", elapsedMs)
            add("overall", combinedCounters.toJson())
            add("latencyMsPerChapter", latStats.toJson())
            add("kouwenRealFullTail", JsonObject().apply {
                add("v8ParityMetrics", kwCounters.toJson())
                add("strictWrongOnlyMetrics", kwStrictWrongCounters.toJson())
                addProperty("nonStoryTotal", kwNonStoryTotal)
                addProperty("nonStoryExact", kwNonStoryExact)
                addProperty("fnShortLt1500", kwFnShort1500)
                addProperty("fnMidGe1500", kwFnMidGe1500)
                add("sidePovChapters", sidePovJson)
                add("vipSoupLocalization", JsonObject().apply {
                    addProperty("soupChapterCount", kwSoupChapters)
                    addProperty("soupProbTriggeredCount", kwSoupTriggered)
                    addProperty("cutParaPredictedCount", kwSoupCutPredicted)
                    addProperty("cutParaPredictedRate", rate(kwSoupCutPredicted, kwSoupChapters))
                    addProperty("meanCutParaIndex", if (kwCutParaIndexes.isEmpty()) 0.0 else kwCutParaIndexes.average())
                    addProperty("meanSoupProb", if (kwSoupProbs.isEmpty()) 0.0 else kwSoupProbs.average())
                })
                add("tailSearchSession", JsonObject().apply {
                    addProperty("earlyStoppedClean", tailSession.earlyStoppedClean)
                    addProperty("probedCount", tailSession.probedTargetIndexes.size)
                    addProperty("firstBadTailIndex", firstBadTail)
                    addProperty("block2840To2931Detected", block2840To2931)
                    addProperty("block2840To2931Total", 91)
                    addProperty("clean2932To2978Preserved", clean2932To2978)
                    addProperty("clean2932To2978Total", 47)
                    addProperty("tail2979To2985Detected", tail2979To2985)
                    addProperty("tail2979To2985Total", 7)
                })
            })
            add("realPirateSamples", JsonObject().apply {
                add("overall", sampleCounters.toJson())
                add("byBook", samplePerBook)
            })
            addProperty("errorCount", combinedErrors.size)
            add("errors", gson.toJsonTree(combinedErrors))
        }
    }

    private fun runNeuralSeamVerifier(
        model: V9NovelGuardModel,
        seamWindowParas: List<String>,
        memStyleIn: FloatArray,
        memPlotIn: FloatArray,
        onEvaluated: (Boolean) -> Unit
    ): V9SeamVerification {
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
        val passed = !cutTriggered && seamContamProb <= 0.35f && soupIdx <= 0.35f
        onEvaluated(passed)
        return V9SeamVerification(
            seamContamProb = seamContamProb,
            soupIndex = soupIdx,
            cutTriggered = cutTriggered,
            reason = if (cutTriggered) "v9_seam_cut_or_contam" else "v9_seam_clean"
        )
    }

    private fun buildOffsetCandidatesWithDecoys(
        primaryChapter: CorpusChapter,
        primaryOrd: Int?,
        altChapters: List<AltCorpusChapter>,
        primarySourceUrl: String,
        primarySourceName: String,
        altSourceUrl: String,
        altSourceName: String,
        simulatedDelta: Int,
        includeMirrorAndOutOfWindow: Boolean
    ): List<V9AlternateChapterCandidate> {
        val out = ArrayList<V9AlternateChapterCandidate>(altChapters.size + 2)
        val primaryCoord = primaryOrd ?: primaryChapter.index
        val primarySub = V8CrossSourceVerifier.extractSubtitleKey(primaryChapter.title)

        for (alt in altChapters) {
            val paras = V9CognitiveChapterValidator.splitCleanParagraphs(alt.text)
            if (paras.isEmpty()) continue
            val altOrd = chapterNormalizer.normalize(alt.title).ordinal
            val altSub = V8CrossSourceVerifier.extractSubtitleKey(alt.title)
            val subMatch = primarySub.length >= 2 && altSub.length >= 2 &&
                (altSub == primarySub || altSub.contains(primarySub) || primarySub.contains(altSub))
            val isTarget = alt.index == primaryChapter.index || subMatch
            val shiftedIndex = if (isTarget) {
                primaryCoord + simulatedDelta
            } else {
                primaryCoord + simulatedDelta + (alt.index - primaryChapter.index)
            }
            out.add(
                V9AlternateChapterCandidate(
                    sourceHost = altSourceUrl,
                    chapterIndex = shiftedIndex,
                    chapterTitle = alt.title,
                    paragraphs = paras,
                    sourceName = altSourceName,
                    chapterOrdinal = altOrd
                )
            )
            if (includeMirrorAndOutOfWindow && isTarget) {
                val primaryHost = V8CrossSourceVerifier.normalizeHost(primarySourceUrl)
                if (primaryHost.isNotBlank()) {
                    out.add(
                        V9AlternateChapterCandidate(
                            sourceHost = "https://m.$primaryHost",
                            chapterIndex = primaryCoord,
                            chapterTitle = alt.title,
                            paragraphs = paras,
                            sourceName = primarySourceName,
                            chapterOrdinal = altOrd
                        )
                    )
                }
                out.add(
                    V9AlternateChapterCandidate(
                        sourceHost = "https://far-offset.example",
                        chapterIndex = primaryCoord + 8,
                        chapterTitle = alt.title,
                        paragraphs = paras,
                        sourceName = "FarOffsetSource",
                        chapterOrdinal = altOrd
                    )
                )
            }
        }
        return out
    }

    private fun resolveHybridWrong(verdict: V8CrossSourceVerdict, singleWrong: Boolean): Boolean {
        return when (verdict) {
            V8CrossSourceVerdict.CONFIRMED_GENUINE -> false
            V8CrossSourceVerdict.CONFIRMED_WRONG -> true
            V8CrossSourceVerdict.UNDECIDED -> singleWrong
        }
    }

    private fun buildErrorRecord(
        suite: String,
        bookTitle: String,
        genre: String,
        source: String,
        category: String,
        chapter: V8ChapterInput,
        expectedLabel: String,
        expectedWrong: Boolean,
        mark: V8ChapterMarkResult?,
        diag: V9ParagraphDiagnostic?,
        head: ChapterHeadMetrics?
    ): ErrorRecord {
        return ErrorRecord(
            suite = suite,
            bookTitle = bookTitle,
            genre = genre,
            source = source,
            category = category,
            chapterIndex = chapter.index,
            chapterTitle = chapter.title,
            chapterLengthChars = chapter.content.length,
            expectedLabel = expectedLabel,
            expectedWrong = expectedWrong,
            predictedState = mark?.state?.name ?: "MISSING",
            branchState = diag?.branchState?.name ?: "NONE",
            reason = mark?.reasons?.joinToString(" | ").orEmpty(),
            soupProb = diag?.soupProb ?: head?.soupProb,
            cutParaIndex = diag?.cutParaIndex ?: head?.cutParaIndex,
            cutProb = head?.cutProb,
            maxParaContamProb = diag?.paraContamProbs?.maxOrNull() ?: head?.maxParaContam,
            tttImmuneRejected = diag?.tttImmuneRejected,
            chapterProbs = head?.chapterProbsMap(),
            styleMatch = head?.styleMatch,
            meanRBook = head?.meanRBook,
            meanRLocal = head?.meanRLocal,
            meanRSink = head?.meanRSink,
            usedFullResolution = head?.usedFullResolution
        )
    }

    private fun mergeAndWriteSuiteReport(
        suiteName: String,
        modelDir: File,
        thresholds: V9ModelThresholds,
        suiteJson: JsonObject
    ) {
        val outPath = System.getenv("V9_EVAL_OUT")?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_METRICS_OUT
        val targetFile = File(outPath)
        synchronized(METRICS_WRITE_LOCK) {
            val root = if (targetFile.isFile) {
                val parsed = JsonParser.parseString(targetFile.readText(Charsets.UTF_8))
                check(parsed.isJsonObject) {
                    "Existing metrics file is not a JSON object: ${targetFile.absolutePath}"
                }
                parsed.asJsonObject
            } else {
                JsonObject()
            }
            val suites = root.getAsJsonObject("suites") ?: JsonObject().also { root.add("suites", it) }
            suites.add(suiteName, suiteJson)

            root.addProperty("updatedAtUtc", Instant.now().toString())
            root.addProperty("lastTargetRun", suiteName)
            root.add("modelInfo", JsonObject().apply {
                addProperty("modelDir", modelDir.absolutePath)
                addProperty("modelFile", File(modelDir, "model_quantized.onnx").absolutePath)
                addProperty("modelSizeBytes", File(modelDir, "model_quantized.onnx").length())
                addProperty("configPresent", File(modelDir, V9NovelGuardModel.CONFIG_FILE_NAME).isFile)
                add("thresholds", gson.toJsonTree(thresholds))
            })

            val summary = JsonObject()
            for ((name, elem) in suites.entrySet()) {
                val obj = elem.asJsonObject
                val overall = when {
                    obj.has("overall") -> obj.getAsJsonObject("overall")
                    obj.has("singleSource") -> obj.getAsJsonObject("singleSource").getAsJsonObject("overall")
                    else -> null
                }
                val lat = obj.getAsJsonObject("latencyMsPerChapter")
                summary.add(name, JsonObject().apply {
                    if (overall != null) {
                        add("f1", overall.get("f1"))
                        add("precision", overall.get("precision"))
                        add("recall", overall.get("recall"))
                        add("cleanFpr", overall.get("fpr"))
                        add("tp", overall.get("tp"))
                        add("fp", overall.get("fp"))
                        add("fn", overall.get("fn"))
                        add("tn", overall.get("tn"))
                    }
                    if (obj.has("hybridCrossSource")) {
                        val h = obj.getAsJsonObject("hybridCrossSource").getAsJsonObject("overall")
                        add("hybridF1", h.get("f1"))
                        add("hybridCleanFpr", h.get("fpr"))
                    }
                    if (obj.has("surgicalStitchingPlusMinus5")) {
                        val s = obj.getAsJsonObject("surgicalStitchingPlusMinus5")
                        add("stitchRecoveryRate", s.get("overallRecoveryRate"))
                        add("seamPassRate", s.get("seamPassRate"))
                    }
                    if (lat != null) {
                        add("p50MsPerChapter", lat.get("p50Ms"))
                        add("p90MsPerChapter", lat.get("p90Ms"))
                        add("meanMsPerChapter", lat.get("meanMs"))
                    }
                })
            }
            root.add("suitesSummary", summary)

            writeTextAtomic(targetFile, gson.toJson(root))
            println("WROTE_V9_METRICS ${targetFile.absolutePath} suite=$suiteName")
        }
    }

    private fun writeTextAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun splitCleanParagraphsForChapter(ch: V8ChapterInput): List<String> {
        val q = qualityGate.inspect(ch)
        return V9CognitiveChapterValidator.splitCleanParagraphs(q.cleanText)
    }

    private fun buildParagraphAlignedSplice(
        baseText: String,
        donorText: String,
        fraction: Double,
        headingLine: String? = null
    ): SplicedText {
        val paras = V9CognitiveChapterValidator.splitCleanParagraphs(baseText)
        val donorSlice = donorText.take(1_200)
        if (paras.size >= 5) {
            val cutPara = (paras.size * fraction).toInt().coerceIn(3, paras.size - 2)
            val prefixText = paras.subList(0, cutPara).joinToString("\n")
            val text = if (headingLine.isNullOrBlank()) {
                "$prefixText\n$donorSlice"
            } else {
                "$prefixText\n$headingLine\n$donorSlice"
            }
            return SplicedText(text = text, trueCutPara = cutPara)
        }
        val cutChar = (baseText.length * fraction).toInt().coerceIn(220, maxOf(220, baseText.length - 120))
        val prefix = baseText.take(cutChar)
        val trueCutPara = V9CognitiveChapterValidator.splitCleanParagraphs(prefix).size
        val text = if (headingLine.isNullOrBlank()) {
            "$prefix\n$donorSlice"
        } else {
            "$prefix\n$headingLine\n$donorSlice"
        }
        return SplicedText(text = text, trueCutPara = trueCutPara)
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
        val takeN = maxOf(8, minOf(24, maxOf(ownFrags.size, fA.size, fB.size)))
        for (i in 0 until takeN) {
            if (i < ownFrags.size && i % 3 == 0) pool.add(ownFrags[i])
            if (fA.isNotEmpty() && i < fA.size) pool.add(fA[fA.size - 1 - i])
            if (fB.isNotEmpty() && i < fB.size) pool.add(fB[(i * 3) % fB.size])
        }
        val poolChars = pool.sumOf { it.length }
        if (poolChars < 900) {
            // Harvest shorter clause fragments (never contiguous 400-char blocks) for short-line dialogue donors.
            val cOwn = splitToClauses(ownText)
            val cA = splitToClauses(foreignA)
            val cB = splitToClauses(foreignB)
            val takeC = maxOf(12, minOf(36, maxOf(cOwn.size, cA.size, cB.size)))
            for (i in 0 until takeC) {
                if (cOwn.isNotEmpty() && i < cOwn.size && i % 3 == 0) pool.add(cOwn[i])
                if (cA.isNotEmpty() && i < cA.size) pool.add(cA[cA.size - 1 - i])
                if (cB.isNotEmpty() && i < cB.size) pool.add(cB[(i * 3) % cB.size])
            }
        }
        if (pool.sumOf { it.length } < 900) {
            // Final fallback: non-adjacent 28-char slices across donors (still scrambled, zero coherent runs).
            val wA = foreignA.chunked(28).map { it.trim() }.filter { it.length >= 12 }
            val wB = foreignB.chunked(28).map { it.trim() }.filter { it.length >= 12 }
            val stepCount = minOf(20, maxOf(wA.size, wB.size))
            for (i in 0 until stepCount step 2) {
                if (i < wA.size) pool.add(wA[wA.size - 1 - i])
                if (i < wB.size) pool.add(wB[(i * 5) % wB.size])
            }
        }
        pool.shuffle(rng)
        val combined = StringBuilder()
        var idx = 0
        while (combined.length < 900 && idx < pool.size) {
            combined.append(pool[idx++]).append('\n')
        }
        return combined.toString().trim()
    }

    private fun splitToSentences(text: String): List<String> {
        return text.split('。', '！', '？', '\n')
            .map { it.trim() }
            .filter { it.length >= 16 }
    }

    private fun splitToClauses(text: String): List<String> {
        return text.split('。', '！', '？', '；', '，', '\n')
            .map { it.trim() }
            .filter { it.length >= 8 }
    }

    private fun pickLongChapter(book: WideSpanBook, rng: Random): CorpusChapter {
        val pool = (book.tail + book.anchors).filter { it.text.length >= 700 }.ifEmpty { book.tail }
        return pool[rng.nextInt(pool.size)]
    }

    private fun selectFarSameBookPair(book: CorpusBook, block: List<CorpusChapter>): Pair<CorpusChapter, CorpusChapter> {
        if (block.size >= 16) {
            return block[block.size - 2] to block[block.size - 1]
        }
        val farInBook = book.chapters.filter { it.index - block[8].index >= 5 }
        if (farInBook.size >= 2) {
            return farInBook[farInBook.size - 2] to farInBook[farInBook.size - 1]
        }
        return block[block.size - 2] to block[block.size - 1]
    }

    private fun selectSequenceBooks(books: List<CorpusBook>): List<CorpusBook> {
        return if (books.size >= 50) {
            books.groupBy { it.genre }.toSortedMap().values.flatMap { it.take(3) }
        } else {
            books.take(minOf(6, books.size))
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

    private fun expectedKouwenLabel(idx: Int): String = when {
        idx == 2842 -> "NON_STORY"
        idx in 2840..2931 -> "WRONG"
        idx >= 2979 -> "WRONG"
        else -> "NORMAL"
    }

    private fun expectedRealPirateLabel(bookName: String, chapterIndex: Int): String = when (bookName) {
        "赘婿" -> "NON_STORY"
        "我在修仙界万古长青" -> if (chapterIndex >= 544) "WRONG" else "NORMAL"
        "成尊" -> if (chapterIndex == 170) "NON_STORY" else "WRONG"
        else -> "NORMAL"
    }

    private fun computeLatencyStats(samples: List<Double>): LatencyStats {
        if (samples.isEmpty()) return LatencyStats(0, 0.0, 0.0, 0.0, 0.0)
        val sorted = samples.sorted()
        return LatencyStats(
            samples = sorted.size,
            p50Ms = percentile(sorted, 0.50),
            p90Ms = percentile(sorted, 0.90),
            meanMs = sorted.average(),
            maxMs = sorted.last()
        )
    }

    private fun percentile(sorted: List<Double>, q: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val rank = ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun rate(num: Int, denom: Int): Double =
        if (denom > 0) num.toDouble() / denom.toDouble() else 0.0

    private fun <T> mapToJsonObject(map: Map<String, T>, convert: (T) -> JsonElement): JsonObject {
        val obj = JsonObject()
        map.toSortedMap().forEach { (k, v) -> obj.add(k, convert(v)) }
        return obj
    }

    private fun List<String>.toLinkedSet(): Set<String> = LinkedHashSet(this)

    private class InMemoryBookStore : V9BookMemoryStore {
        private val snapshots = HashMap<String, ByteArray>()
        override fun load(bookKey: String): V9BookMemorySnapshot? {
            return snapshots[bookKey]?.let { V9BookMemorySnapshot.fromBytes(it) }
        }

        override fun save(bookKey: String, snapshot: V9BookMemorySnapshot) {
            snapshots[bookKey] = snapshot.toBytes()
        }
    }

    private class RecordingAnalyzer(
        private val delegate: V9ChapterAnalyzer
    ) : V9ChapterAnalyzer {
        override val thresholds: V9ModelThresholds
            get() = delegate.thresholds

        val allLatenciesMs = ArrayList<Double>()
        private val runRecords = HashMap<List<String>, ArrayDeque<ChapterHeadMetrics>>()

        fun clearRunRecords() {
            runRecords.clear()
        }

        fun consumeForChapter(chapter: V8ChapterInput): ChapterHeadMetrics? {
            val paras = V9CognitiveChapterValidator.splitCleanParagraphs(
                V8ChapterQualityGate().inspect(chapter).cleanText
            )
            val q = runRecords[paras] ?: return null
            return if (q.isEmpty()) null else q.removeFirst()
        }

        override fun analyzeChapter(
            prevTail: String?,
            paragraphs: List<String>,
            nextHead: String?,
            memStyleIn: FloatArray,
            memPlotIn: FloatArray,
            maxSeqLen: Int,
            allowFullResolutionRetry: Boolean
        ): V9ChapterAnalysis {
            val t0 = System.nanoTime()
            val analysis = delegate.analyzeChapter(
                prevTail = prevTail,
                paragraphs = paragraphs,
                nextHead = nextHead,
                memStyleIn = memStyleIn,
                memPlotIn = memPlotIn,
                maxSeqLen = maxSeqLen,
                allowFullResolutionRetry = allowFullResolutionRetry
            )
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            if (paragraphs.isNotEmpty()) {
                allLatenciesMs.add(elapsedMs)
                val meanRBook = meanProbeCol(analysis.paraProbeSummary, 0)
                val meanRLocal = meanProbeCol(analysis.paraProbeSummary, 1)
                val meanRSink = meanProbeCol(analysis.paraProbeSummary, 2)
                runRecords.getOrPut(paragraphs) { ArrayDeque() }.addLast(
                    ChapterHeadMetrics(
                        chapterProbs = analysis.chapterProbs.copyOf(),
                        soupProb = analysis.soupProb,
                        cutParaIndex = analysis.cutParaIndex,
                        cutProb = analysis.cutProb,
                        maxParaContam = analysis.paraContamProbs.maxOrNull() ?: 0f,
                        styleMatch = analysis.styleMatch,
                        meanRBook = meanRBook,
                        meanRLocal = meanRLocal,
                        meanRSink = meanRSink,
                        usedFullResolution = analysis.usedFullResolution,
                        elapsedMs = elapsedMs
                    )
                )
            }
            return analysis
        }

        private fun meanProbeCol(summary: Array<FloatArray>, col: Int): Float {
            if (summary.isEmpty()) return 0f
            var acc = 0.0
            for (row in summary) {
                acc += row[col].toDouble()
            }
            return (acc / summary.size.toDouble()).toFloat()
        }
    }

    private class ConfusionCounters {
        var tp = 0
        var fp = 0
        var fn = 0
        var tn = 0
        var inconclusive = 0
        var nonStory = 0
        var badExtraction = 0

        fun record(expectedWrong: Boolean, predWrong: Boolean, state: V8ChapterMarkState) {
            when {
                expectedWrong && predWrong -> tp++
                !expectedWrong && predWrong -> fp++
                expectedWrong && !predWrong -> fn++
                else -> tn++
            }
            when (state) {
                V8ChapterMarkState.INCONCLUSIVE -> inconclusive++
                V8ChapterMarkState.NON_STORY -> nonStory++
                V8ChapterMarkState.BAD_EXTRACTION -> badExtraction++
                else -> Unit
            }
        }

        fun recordNonStory() {
            nonStory++
        }

        fun addFrom(other: ConfusionCounters) {
            tp += other.tp
            fp += other.fp
            fn += other.fn
            tn += other.tn
            inconclusive += other.inconclusive
            nonStory += other.nonStory
            badExtraction += other.badExtraction
        }

        val precision: Double
            get() = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
        val recall: Double
            get() = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
        val f1: Double
            get() = if (precision + recall > 0.0) 2.0 * precision * recall / (precision + recall) else 0.0
        val fpr: Double
            get() = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("tp", tp)
            addProperty("fp", fp)
            addProperty("fn", fn)
            addProperty("tn", tn)
            addProperty("total", tp + fp + fn + tn)
            addProperty("precision", precision)
            addProperty("recall", recall)
            addProperty("f1", f1)
            addProperty("fpr", fpr)
            addProperty("inconclusiveCount", inconclusive)
            addProperty("nonStoryCount", nonStory)
            addProperty("badExtractionCount", badExtraction)
        }
    }

    private class SpliceLocalizationTracker {
        var attempts = 0
        var detectedAsWrong = 0
        var cutPredicted = 0
        var exactMatch = 0
        var withinOnePara = 0
        var withinTwoParas = 0
        private val absParaErrors = ArrayList<Int>()
        private val absCharErrors = ArrayList<Int>()

        fun record(
            detectedWrong: Boolean,
            predCutPara: Int?,
            trueCutPara: Int,
            paragraphs: List<String>
        ) {
            attempts++
            if (detectedWrong) detectedAsWrong++
            if (predCutPara != null) {
                cutPredicted++
                val paraErr = abs(predCutPara - trueCutPara)
                absParaErrors.add(paraErr)
                if (paraErr == 0) exactMatch++
                if (paraErr <= 1) withinOnePara++
                if (paraErr <= 2) withinTwoParas++
                if (predCutPara in 0..paragraphs.size && trueCutPara in 0..paragraphs.size) {
                    val predChar = charOffsetAtPara(paragraphs, predCutPara)
                    val trueChar = charOffsetAtPara(paragraphs, trueCutPara)
                    absCharErrors.add(abs(predChar - trueChar))
                }
            }
        }

        private fun charOffsetAtPara(paragraphs: List<String>, paraIdx: Int): Int {
            var off = 0
            for (i in 0 until paraIdx.coerceAtMost(paragraphs.size)) {
                off += paragraphs[i].length + 1
            }
            return off
        }

        fun addFrom(other: SpliceLocalizationTracker) {
            attempts += other.attempts
            detectedAsWrong += other.detectedAsWrong
            cutPredicted += other.cutPredicted
            exactMatch += other.exactMatch
            withinOnePara += other.withinOnePara
            withinTwoParas += other.withinTwoParas
            absParaErrors.addAll(other.absParaErrors)
            absCharErrors.addAll(other.absCharErrors)
        }

        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("attempts", attempts)
            addProperty("detectedAsWrong", detectedAsWrong)
            addProperty("cutPredicted", cutPredicted)
            addProperty("exactParaMatch", exactMatch)
            addProperty("within1ParaMatch", withinOnePara)
            addProperty("within2ParaMatch", withinTwoParas)
            addProperty("exactParaAccuracy", if (cutPredicted > 0) exactMatch.toDouble() / cutPredicted else 0.0)
            addProperty("within1ParaAccuracy", if (cutPredicted > 0) withinOnePara.toDouble() / cutPredicted else 0.0)
            addProperty("endToEndWithin1ParaAccuracy", if (attempts > 0) withinOnePara.toDouble() / attempts else 0.0)
            addProperty("maeParagraphs", if (absParaErrors.isNotEmpty()) absParaErrors.average() else 0.0)
            addProperty("maeChars", if (absCharErrors.isNotEmpty()) absCharErrors.average() else 0.0)
        }

        fun toRawCountsJson(): JsonObject = JsonObject().apply {
            addProperty("attempts", attempts)
            addProperty("detectedAsWrong", detectedAsWrong)
            addProperty("cutPredicted", cutPredicted)
            addProperty("exactMatch", exactMatch)
            addProperty("withinOnePara", withinOnePara)
            addProperty("withinTwoParas", withinTwoParas)
            addProperty("absParaError", absParaErrors.sumOf { it.toLong() })
            addProperty("absCharError", absCharErrors.sumOf { it.toLong() })
        }
    }

    private class BranchSuspensionTracker {
        var cleanChaptersEvaluated = 0
        var promotedFromSuspended = 0
        var trippedFromSuspended = 0
        var unresolvedSuspended = 0

        fun recordCleanMark(
            chapterIndex: Int,
            mark: V8ChapterMarkResult?,
            needsFutureContextIndexes: Set<Int>
        ) {
            cleanChaptersEvaluated++
            val reasons = mark?.reasons.orEmpty()
            when {
                reasons.any { it.contains("v9 promotedBranch=true") } -> promotedFromSuspended++
                reasons.any { it.contains("v9 trippedBranch=") } -> trippedFromSuspended++
                chapterIndex in needsFutureContextIndexes -> unresolvedSuspended++
            }
        }

        fun addFrom(other: BranchSuspensionTracker) {
            cleanChaptersEvaluated += other.cleanChaptersEvaluated
            promotedFromSuspended += other.promotedFromSuspended
            trippedFromSuspended += other.trippedFromSuspended
            unresolvedSuspended += other.unresolvedSuspended
        }

        fun toJson(): JsonObject {
            val totalEverSuspended = promotedFromSuspended + trippedFromSuspended + unresolvedSuspended
            val convRate = if (totalEverSuspended > 0) promotedFromSuspended.toDouble() / totalEverSuspended else 1.0
            return JsonObject().apply {
                addProperty("cleanChaptersEvaluated", cleanChaptersEvaluated)
                addProperty("totalCleanEverSuspended", totalEverSuspended)
                addProperty("promotedToMainCount", promotedFromSuspended)
                addProperty("trippedToBrokenCount", trippedFromSuspended)
                addProperty("unresolvedSuspendedCount", unresolvedSuspended)
                addProperty("cleanSuspensionConvergenceRate", convRate)
            }
        }
    }

    private data class LatencyStats(
        val samples: Int,
        val p50Ms: Double,
        val p90Ms: Double,
        val meanMs: Double,
        val maxMs: Double
    ) {
        fun toJson(): JsonObject = JsonObject().apply {
            addProperty("samples", samples)
            addProperty("p50Ms", p50Ms)
            addProperty("p90Ms", p90Ms)
            addProperty("meanMs", meanMs)
            addProperty("maxMs", maxMs)
        }
    }

    private data class ChapterHeadMetrics(
        val chapterProbs: FloatArray,
        val soupProb: Float,
        val cutParaIndex: Int?,
        val cutProb: Float,
        val maxParaContam: Float,
        val styleMatch: Float,
        val meanRBook: Float,
        val meanRLocal: Float,
        val meanRSink: Float,
        val usedFullResolution: Boolean,
        val elapsedMs: Double
    ) {
        fun chapterProbsMap(): Map<String, Float> = linkedMapOf(
            "cleanContiguous" to chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_CLEAN_CONTIGUOUS],
            "wholeForeign" to chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN],
            "midSplice" to chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE],
            "vipSoup" to chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP],
            "nonStoryOrStub" to chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB]
        )
    }

    private data class ErrorRecord(
        val suite: String,
        val bookTitle: String,
        val genre: String,
        val source: String,
        val category: String,
        val chapterIndex: Int,
        val chapterTitle: String,
        val chapterLengthChars: Int,
        val expectedLabel: String,
        val expectedWrong: Boolean,
        val predictedState: String,
        val branchState: String,
        val reason: String,
        val soupProb: Float?,
        val cutParaIndex: Int?,
        val cutProb: Float?,
        val maxParaContamProb: Float?,
        val tttImmuneRejected: Boolean?,
        val chapterProbs: Map<String, Float>?,
        val styleMatch: Float?,
        val meanRBook: Float?,
        val meanRLocal: Float?,
        val meanRSink: Float?,
        val usedFullResolution: Boolean?
    )

    private data class ExpectedChapterSpec(
        val category: String,
        val expectedWrong: Boolean,
        val trueCutPara: Int? = null
    )

    private data class SplicedText(
        val text: String,
        val trueCutPara: Int
    )

    private data class ParsedTargets(
        val explicitSingleOrList: Boolean,
        val targets: Set<String>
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
    private data class CompleteChapter(
        val index: Int = 0,
        val title: String = "",
        val text: String = "",
        val isNotice: Boolean = false,
        val hasPiratePlaceholder: Boolean = false,
        val isShortStub: Boolean = false
    )
    private data class CompleteBook(
        val title: String = "",
        val author: String = "",
        val genre: String = "",
        val source: String = "",
        val totalToc: Int = 0,
        val lengthBucket: String = "medium",
        val chapters: List<CompleteChapter> = emptyList()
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
        private const val SUITE_HOLDOUT_100 = "holdout100"
        private const val SUITE_WIDESPAN_40 = "widespan40"
        private const val SUITE_LIVE_PIRATE = "livepirate"
        private const val SUITE_DEV_200 = "dev200"
        private const val SUITE_MULTIGENRE = "multigenre"
        private const val SUITE_BLIND_1000 = "blind1000"

        private val ALL_SUITES = linkedSetOf(
            SUITE_HOLDOUT_100,
            SUITE_WIDESPAN_40,
            SUITE_LIVE_PIRATE,
            SUITE_DEV_200,
            SUITE_MULTIGENRE,
            SUITE_BLIND_1000
        )
        private val OFFSET_DELTAS = listOf(-5, -3, -2, 2, 3, 5)
        private val METRICS_WRITE_LOCK = Any()

        private const val DEFAULT_BGE_CORPUS_DIR =
            "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval"
        private const val DEFAULT_LIVE_CORPUS_DIR =
            "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/v6_live_eval"
        private const val DEFAULT_BLIND_CORPUS_DIR =
            "/Users/macbook/Documents/project/reader/ml/data_cache"
        private const val DEFAULT_METRICS_OUT =
            "/Users/macbook/.gemini/antigravity/brain/a6163180-dc0c-4e67-b041-a054beef8d8d/scratch/v9_blind_eval_metrics.json"

        private val AUTHOR_NOTE_APPEND = "———————\n作者有话要说：\n关于本作人物设定与历史背景考据，" +
            "当年礼法与官制沿革甚多，下面补充一段千字文献梳理与考辨说明，供读者参考阅读。".repeat(12)
    }
}
