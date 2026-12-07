package com.ldp.reader.sourceengine.content.v8

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.legado.LegadoSourceImporter
import com.ldp.reader.sourceengine.model.BookSource
import com.ldp.reader.sourceengine.model.NormalizedChapterTitle
import com.ldp.reader.sourceengine.model.SourceBookDetail
import com.ldp.reader.sourceengine.model.SourceChapter
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class V8BgeCorpusEvalTest {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    private fun resolveEvalEnv(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key ->
            System.getProperty(key)?.takeIf { it.isNotBlank() }
                ?: System.getenv(key)?.takeIf { it.isNotBlank() }
        }

    @Test
    fun evaluatesBgeAndDetectorOnRealMultiBookCorpus() {
        val runHoldout = System.getenv("V8_BGE_RUN_HOLDOUT") == "1"
        val runWidespan = System.getenv("V8_BGE_RUN_WIDESPAN") == "1"
        assumeTrue("skipping default corpus eval while V8_BGE_RUN_HOLDOUT/WIDESPAN=1", !runHoldout && !runWidespan)
        val corpusPath = resolveEvalEnv("v8BgeEvalCorpus", "V8_BGE_EVAL_CORPUS", "V8_BGE_CORPUS")
        assumeTrue("set -Dv8BgeEvalCorpus, V8_BGE_EVAL_CORPUS, or V8_BGE_CORPUS to run BGE corpus eval", !corpusPath.isNullOrBlank())
        runFullCorpusEvaluation(File(corpusPath!!), tag = "DEV_CORPUS_EVAL")
    }

    @Test
    fun evaluatesHoldout100CorpusWhenRequested() {
        assumeTrue("set V8_BGE_RUN_HOLDOUT=1 to run Holdout-100 eval", System.getenv("V8_BGE_RUN_HOLDOUT") == "1")
        val corpusPath = resolveEvalEnv("v8BgeEvalCorpus", "V8_BGE_EVAL_CORPUS", "V8_BGE_CORPUS")
        assertTrue("set V8_BGE_CORPUS or V8_BGE_EVAL_CORPUS when V8_BGE_RUN_HOLDOUT=1", !corpusPath.isNullOrBlank())
        runFullCorpusEvaluation(File(corpusPath!!), tag = "BLIND_HOLDOUT_100_EVAL")
    }

    private fun runFullCorpusEvaluation(corpusFile: File, tag: String) {
        assertTrue("missing corpus file: ${corpusFile.absolutePath}", corpusFile.isFile)

        val modelDirPath = resolveEvalEnv("v8BgeEvalModelDir", "V8_BGE_EVAL_MODEL_DIR", "V8_BGE_MODEL_DIR", "V8_BGE_MODEL")
            ?: defaultModelAssetDir().absolutePath
        val modelDir = File(modelDirPath)
        val modelFile = File(modelDir, "model_quantized.onnx")
        val vocabFile = File(modelDir, "vocab.txt")
        assertTrue("missing model_quantized.onnx at ${modelFile.absolutePath}", modelFile.isFile)
        assertTrue("missing vocab.txt at ${vocabFile.absolutePath}", vocabFile.isFile)

        val configText = File(modelDir, "config.json").takeIf { it.isFile }?.readText().orEmpty()
        val modelNameOrPath = Regex(""""_name_or_path"\s*:\s*"([^"]+)"""").find(configText)?.groupValues?.get(1)
            ?: modelDir.name

        val corpus = gson.fromJson(corpusFile.readText(Charsets.UTF_8), CorpusData::class.java)
        val validBooks = corpus.books.filter { it.chapters.size >= 14 }
        assertTrue("need at least 4 books with >= 14 chapters, got ${validBooks.size}", validBooks.size >= 4)

        val rng = Random(42)

        val workers = (resolveEvalEnv("V8_BGE_EVAL_WORKERS", "V8_BGE_THREADS")?.toIntOrNull() ?: 1).coerceIn(1, 8)
        val cacheFile = resolveEvalEnv("V8_BGE_EVAL_CACHE_FILE", "V8_BGE_CACHE")?.let(::File)

        println("=== V8_CORPUS_EVAL_START tag=$tag ===")
        println("MODEL_DIR=${modelDir.absolutePath} NAME_OR_PATH=$modelNameOrPath SIZE_BYTES=${modelFile.length()}")
        println("BOOKS=${validBooks.size} TOTAL_CHAPTERS=${validBooks.sumOf { it.chapters.size }} WORKERS=$workers CACHE_FILE=${cacheFile?.absolutePath ?: "none"}")
        validBooks.forEach { b ->
            println("  BOOK title=${b.title} genre=${b.genre} source=${b.source} chapters=${b.chapters.size}")
        }

        PooledCachedBgeSemanticModel(
            modelFile = modelFile,
            vocabFile = vocabFile,
            maxTokens = 224,
            workers = workers,
            cacheFile = cacheFile
        ).use { model ->
            // 0. Per-book cast profile summary & signal ROC-AUCs (Cast, Bigram, Half-Cosine Splice)
            val firstPersonByBook = evaluateCastAndBigramSignals(validBooks, rng)

            // 1. Pairwise cosine distributions & ROC-AUC
            evaluatePairwiseCosines(model, validBooks, rng)

            // 2. Single-chapter V8PsbmtDetector evaluation (original 6 categories + mid-splice cutoffs)
            val detectorThreadLocal = ThreadLocal.withInitial { V8PsbmtDetector(semanticModel = model) }
            val validatorThreadLocal = ThreadLocal.withInitial { V8SourceChapterValidator(semanticModel = model) }
            val qualityGate = V8ChapterQualityGate()
            val origCases = buildSingleChapterCases(validBooks, rng)
            assertTrue("expected >= 150 single-chapter cases, got ${origCases.size}", origCases.size >= 150)
            val midSpliceCases = buildMidSpliceCases(validBooks, rng)

            val statsBefore = model.cacheStats()
            val startedAt = System.currentTimeMillis()
            val origOutcomes = parallelMapChunked(origCases, workers) { c ->
                c to detectorThreadLocal.get().detect(
                    V8PsbmtInput(
                        previousChapters = c.previous,
                        current = c.current,
                        nextChapters = c.next
                    )
                )
            }
            val origElapsedMs = System.currentTimeMillis() - startedAt
            val origStats = model.cacheStats().deltaSince(statsBefore)
            println("=== ORIGINAL_6CAT_SINGLE_EVAL ===")
            printSingleChapterReport(origOutcomes, origElapsedMs, origStats)

            val midBefore = model.cacheStats()
            val midStartedAt = System.currentTimeMillis()
            val midOutcomes = parallelMapChunked(midSpliceCases, workers) { c ->
                c to detectorThreadLocal.get().detect(
                    V8PsbmtInput(
                        previousChapters = c.previous,
                        current = c.current,
                        nextChapters = c.next
                    )
                )
            }
            val midElapsedMs = System.currentTimeMillis() - midStartedAt
            val midStats = model.cacheStats().deltaSince(midBefore)
            val combinedOutcomes = origOutcomes + midOutcomes
            println("=== MID_SPLICE_AND_COMBINED_EVAL ===")
            printMidSpliceReport(midOutcomes, combinedOutcomes, midElapsedMs, midStats)
            printGenreAndErrorAnalysis(origOutcomes, combinedOutcomes, firstPersonByBook)
            printRawVsStoryQualityReport(combinedOutcomes, qualityGate, firstPersonByBook)

            // 3. End-to-end V8SourceChapterValidator + V8TailBoundarySelector sequence evaluation
            val origSequences = buildSequenceCases(validBooks, rng)
            val seqBefore = model.cacheStats()
            val seqStartedAt = System.currentTimeMillis()
            val origSeqOutcomes = parallelMapChunked(origSequences, workers) { seq ->
                seq to validatorThreadLocal.get().validate(seq.request)
            }
            val seqElapsedMs = System.currentTimeMillis() - seqStartedAt
            val seqStats = model.cacheStats().deltaSince(seqBefore)
            println("=== ORIGINAL_SEQUENCE_EVAL ===")
            printSequenceReport(origSeqOutcomes, seqElapsedMs, seqStats)

            val extSequences = buildExtendedSequenceCases(validBooks, rng)
            val extSeqStartedAt = System.currentTimeMillis()
            val extSeqBefore = model.cacheStats()
            val extSeqOutcomes = parallelMapChunked(extSequences, workers) { seq ->
                seq to validatorThreadLocal.get().validate(seq.request)
            }
            println("=== EXTENDED_SEQUENCE_EVAL ===")
            printSequenceReport(extSeqOutcomes, System.currentTimeMillis() - extSeqStartedAt, model.cacheStats().deltaSince(extSeqBefore), includeAllCategoriesInBoundary = true)

            // 4. Deep tail O(log N) search simulation using real corpus chapters + real BGE detector
            evaluateDeepTailSearch(validatorThreadLocal.get(), validBooks, rng)
        }
        println("=== V8_CORPUS_EVAL_END tag=$tag ===")
    }

    @Test
    fun evaluatesWideSpanAndCrossSourceWhenRequested() {
        assumeTrue("set V8_BGE_RUN_WIDESPAN=1 to run Wide-Span & Cross-Source eval", System.getenv("V8_BGE_RUN_WIDESPAN") == "1")
        val corpusPath = resolveEvalEnv("v8BgeEvalCorpus", "V8_BGE_EVAL_CORPUS", "V8_BGE_CORPUS")
        assertTrue("set V8_BGE_CORPUS or V8_BGE_EVAL_CORPUS when V8_BGE_RUN_WIDESPAN=1", !corpusPath.isNullOrBlank())
        val corpusFile = File(corpusPath!!)
        assertTrue("missing wide-span corpus file: ${corpusFile.absolutePath}", corpusFile.isFile)

        val modelDirPath = resolveEvalEnv("v8BgeEvalModelDir", "V8_BGE_EVAL_MODEL_DIR", "V8_BGE_MODEL_DIR", "V8_BGE_MODEL")
            ?: defaultModelAssetDir().absolutePath
        val modelDir = File(modelDirPath)
        val modelFile = File(modelDir, "model_quantized.onnx")
        val vocabFile = File(modelDir, "vocab.txt")
        assertTrue("missing model_quantized.onnx at ${modelFile.absolutePath}", modelFile.isFile)
        assertTrue("missing vocab.txt at ${vocabFile.absolutePath}", vocabFile.isFile)

        val workers = (resolveEvalEnv("V8_BGE_EVAL_WORKERS", "V8_BGE_THREADS")?.toIntOrNull() ?: 1).coerceIn(1, 8)
        val cacheFile = resolveEvalEnv("V8_BGE_EVAL_CACHE_FILE", "V8_BGE_CACHE")?.let(::File)
        val wsCorpus = gson.fromJson(corpusFile.readText(Charsets.UTF_8), WideSpanCorpusData::class.java)
        val books = wsCorpus.books.filter { it.anchors.size >= 4 && it.tail.isNotEmpty() }
        assertTrue("need wide-span books with anchors & tail, got ${books.size}", books.size >= 4)

        val rng = Random(42)
        val qualityGate = V8ChapterQualityGate()

        println("=== V8_WIDESPAN_EVAL_START ===")
        println("BOOKS=${books.size} TOUGH=${books.count { it.isToughClassic }} ALT_BOOKS=${books.count { !it.altSourceName.isNullOrBlank() && it.altChapters.isNotEmpty() }} WORKERS=$workers CACHE=${cacheFile?.absolutePath ?: "none"}")

        // 1. Raw front non-story filtering & clean anchor selection
        val frontCounts = LinkedHashMap<V8ChapterQualityType, Int>()
        val excludedFrontSamples = ArrayList<String>()
        var totalFront = 0
        var excludedFront = 0
        var totalAnchors = 0
        var cleanAnchorTotal = 0
        val cleanAnchorsByBook = LinkedHashMap<WideSpanBook, List<CorpusChapter>>()

        for (b in books) {
            for (ch in b.rawFront) {
                totalFront += 1
                val q = qualityGate.inspect(V8ChapterInput(ch.index, ch.title, ch.text))
                frontCounts[q.type] = (frontCounts[q.type] ?: 0) + 1
                if (!q.usableForStory) {
                    excludedFront += 1
                    if (excludedFrontSamples.size < 30) {
                        excludedFrontSamples.add("${b.title} ch=${ch.index}(${ch.title.take(16)}) -> ${q.type} [${q.reasons.joinToString(";")}]")
                    }
                }
            }
            totalAnchors += b.anchors.size
            val cleanAnchors = b.anchors.filter { ch ->
                qualityGate.inspect(V8ChapterInput(ch.index, ch.title, ch.text)).usableForStory
            }
            cleanAnchorTotal += cleanAnchors.size
            cleanAnchorsByBook[b] = if (cleanAnchors.size >= 2) cleanAnchors else b.anchors
        }
        println("WIDESPAN_FRONT_QUALITY totalFront=$totalFront excludedNonStory=$excludedFront cleanAnchors=$cleanAnchorTotal/$totalAnchors types=$frontCounts")
        excludedFrontSamples.forEach { println("  FRONT_EXCLUDED: $it") }

        PooledCachedBgeSemanticModel(
            modelFile = modelFile,
            vocabFile = vocabFile,
            maxTokens = 224,
            workers = workers,
            cacheFile = cacheFile
        ).use { model ->
            val detectorThreadLocal = ThreadLocal.withInitial { V8PsbmtDetector(semanticModel = model) }
            val validatorThreadLocal = ThreadLocal.withInitial { V8SourceChapterValidator(semanticModel = model) }

            data class WideEvalCase(
                val kind: String,
                val expectedWrong: Boolean,
                val book: WideSpanBook,
                val tailChapter: CorpusChapter,
                val input: V8PsbmtInput,
                val spliceCutOffset: Int? = null
            )

            val wsCases = ArrayList<WideEvalCase>()
            val sameGenrePool = books.associateWith { b -> books.filter { o -> o.title != b.title && o.genre == b.genre } }
            val crossGenrePool = books.associateWith { b -> books.filter { o -> o.title != b.title && o.genre != b.genre } }

            fun pickDonorChapter(pool: List<WideSpanBook>): CorpusChapter? {
                if (pool.isEmpty()) return null
                val donorBook = pool[rng.nextInt(pool.size)]
                val poolChs = (donorBook.tail + donorBook.anchors).filter { it.text.length >= 700 }
                return poolChs.ifEmpty { donorBook.tail }.let { list -> list[rng.nextInt(list.size)] }
            }

            val bookProfiles = LinkedHashMap<WideSpanBook, Pair<V8BookCastProfile?, V8SalientNgramProfile?>>()
            for (b in books) {
                val anchors = cleanAnchorsByBook.getValue(b)
                val prevCtx = anchors.map { V8ChapterContext(it.index, it.title, it.text) }
                val cleanBodies = anchors.map { detectorThreadLocal.get().cleanBody(it.text, it.title).take(2600) }
                val castProf = V8BookCastProfile.build(
                    referenceTexts = anchors.map { it.text },
                    bookTitle = b.title,
                    referenceTitles = anchors.map { it.title }
                ).takeIf { it.reliable }
                val salProf = if (cleanBodies.size >= 2) V8SalientNgramProfile.build(cleanBodies).takeIf { it.reliable } else null
                bookProfiles[b] = castProf to salProf

                val altIdxSet = b.altChapters.mapTo(HashSet()) { it.index }

                b.tail.forEachIndexed { idx, t ->
                    val next = listOfNotNull(b.tail.getOrNull(idx + 1)?.let { V8ChapterContext(it.index, it.title, it.text) })
                    wsCases.add(
                        WideEvalCase(
                            kind = "CLEAN_TAIL",
                            expectedWrong = false,
                            book = b,
                            tailChapter = t,
                            input = V8PsbmtInput(
                                previousChapters = prevCtx,
                                current = V8ChapterContext(t.index, t.title, t.text),
                                nextChapters = next,
                                allReferenceTexts = cleanBodies
                            )
                        )
                    )
                }

                val orderedTailIndices = b.tail.indices.sortedByDescending { b.tail[it].index in altIdxSet }
                val wrongTargets = orderedTailIndices.take(minOf(6, b.tail.size))
                wrongTargets.forEachIndexed { k, tIdx ->
                    val t = b.tail[tIdx]
                    val useSame = k % 2 == 1 && sameGenrePool.getValue(b).isNotEmpty()
                    val donor = pickDonorChapter(if (useSame) sameGenrePool.getValue(b) else crossGenrePool.getValue(b))
                        ?: return@forEachIndexed
                    val next = listOfNotNull(b.tail.getOrNull(tIdx + 1)?.let { V8ChapterContext(it.index, it.title, it.text) })
                    wsCases.add(
                        WideEvalCase(
                            kind = if (useSame) "WRONG_SAME" else "WRONG_CROSS",
                            expectedWrong = true,
                            book = b,
                            tailChapter = t,
                            input = V8PsbmtInput(
                                previousChapters = prevCtx,
                                current = V8ChapterContext(t.index, t.title, donor.text),
                                nextChapters = next,
                                allReferenceTexts = cleanBodies
                            )
                        )
                    )
                }

                val spliceFracs = listOf(0.35, 0.50, 0.65, 0.50)
                val spliceTargets = orderedTailIndices.take(minOf(4, b.tail.size))
                spliceTargets.forEachIndexed { k, tIdx ->
                    val t = b.tail[tIdx]
                    val useSame = k == 2 && sameGenrePool.getValue(b).isNotEmpty()
                    val donor = pickDonorChapter(if (useSame) sameGenrePool.getValue(b) else crossGenrePool.getValue(b))
                        ?: return@forEachIndexed
                    val frac = spliceFracs[k % spliceFracs.size]
                    val cut = (t.text.length * frac).toInt().coerceIn(220, maxOf(220, t.text.length - 100))
                    val heading = if (k == 3) "\n第888章 天外异变\n" else "\n"
                    val splicedText = t.text.take(cut) + heading + donor.text.take(1200)
                    val next = listOfNotNull(b.tail.getOrNull(tIdx + 1)?.let { V8ChapterContext(it.index, it.title, it.text) })
                    val kind = when {
                        k == 3 -> "SPLICE_HEADING"
                        useSame -> "SPLICE_SAME"
                        else -> "SPLICE_CROSS"
                    }
                    wsCases.add(
                        WideEvalCase(
                            kind = kind,
                            expectedWrong = true,
                            book = b,
                            tailChapter = t,
                            input = V8PsbmtInput(
                                previousChapters = prevCtx,
                                current = V8ChapterContext(t.index, t.title, splicedText),
                                nextChapters = next,
                                allReferenceTexts = cleanBodies
                            ),
                            spliceCutOffset = cut
                        )
                    )
                }
            }

            val t0 = System.currentTimeMillis()
            val outcomes = parallelMapChunked(wsCases, workers) { c ->
                c to detectorThreadLocal.get().detect(c.input)
            }
            val elapsedMs = System.currentTimeMillis() - t0

            val qualityMap = outcomes.associate { (c, _) ->
                c to qualityGate.inspect(V8ChapterInput(c.input.current.index, c.input.current.title, c.input.current.text))
            }
            println("WIDESPAN_SINGLE_SOURCE_EVAL cases=${outcomes.size} elapsedMs=$elapsedMs")
            for (kind in listOf("CLEAN_TAIL", "WRONG_CROSS", "WRONG_SAME", "SPLICE_CROSS", "SPLICE_SAME", "SPLICE_HEADING")) {
                val list = outcomes.filter { it.first.kind == kind }
                val listStory = list.filter { qualityMap.getValue(it.first).usableForStory }
                val wrong = list.count { it.second.status == V8PsbmtStatus.WRONG_CONFIRMED }
                val susp = list.count { it.second.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED }
                val wrongStory = listStory.count { it.second.status == V8PsbmtStatus.WRONG_CONFIRMED }
                println(
                    String.format(
                        Locale.ROOT,
                        "  %-16s raw=%3d WRONG=%3d SUSP=%3d | story=%3d WRONG=%3d",
                        kind, list.size, wrong, susp, listStory.size, wrongStory
                    )
                )
            }
            fun printWsSummary(tagLabel: String, items: List<Pair<WideEvalCase, V8PsbmtResult>>) {
                var tp = 0; var fp = 0; var fn = 0; var tn = 0
                for ((c, r) in items) {
                    val pred = r.status == V8PsbmtStatus.WRONG_CONFIRMED
                    if (c.expectedWrong && pred) tp++
                    else if (!c.expectedWrong && pred) fp++
                    else if (c.expectedWrong && !pred) fn++
                    else tn++
                }
                val p = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
                val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
                val f1 = if (p + rec > 0) 2 * p * rec / (p + rec) else 0.0
                val fpr = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
                println(String.format(Locale.ROOT, "  %-24s TP=%3d FP=%3d FN=%3d TN=%3d P=%.4f R=%.4f F1=%.4f FPR=%.4f", tagLabel, tp, fp, fn, tn, p, rec, f1, fpr))
            }
            printWsSummary("WIDESPAN_RAW_ALL", outcomes)
            printWsSummary("WIDESPAN_STORY_ALL", outcomes.filter { qualityMap.getValue(it.first).usableForStory })

            val seqCases = ArrayList<SeqCase>()
            for (b in books) {
                val anchors = cleanAnchorsByBook.getValue(b)
                val ctxInputs = anchors.map { V8ChapterInput(it.index, it.title, it.text) }
                val tailInputs = b.tail.map { V8ChapterInput(it.index, it.title, it.text) }
                seqCases.add(
                    SeqCase(
                        category = "WS_CLEAN_TAIL",
                        expectedWrongIndices = emptySet(),
                        expectedBoundaryOrdinal = null,
                        request = V8SourceRunRequest(
                            title = b.title,
                            author = b.author,
                            sourceKey = "ws-clean-${b.title}",
                            chapters = ctxInputs + tailInputs,
                            markableChapterIndexes = b.tail.map { it.index }.toSet(),
                            contextChapterIndexes = anchors.map { it.index }.toSet()
                        )
                    )
                )
                val donor = pickDonorChapter(crossGenrePool.getValue(b)) ?: continue
                val badTailInputs = b.tail.mapIndexed { idx, t ->
                    if (idx >= b.tail.size - 4) V8ChapterInput(t.index, t.title, donor.text)
                    else V8ChapterInput(t.index, t.title, t.text)
                }
                seqCases.add(
                    SeqCase(
                        category = "WS_BAD_TAIL_4",
                        expectedWrongIndices = b.tail.takeLast(4).map { it.index }.toSet(),
                        expectedBoundaryOrdinal = null,
                        request = V8SourceRunRequest(
                            title = b.title,
                            author = b.author,
                            sourceKey = "ws-bad-${b.title}",
                            chapters = ctxInputs + badTailInputs,
                            markableChapterIndexes = b.tail.map { it.index }.toSet(),
                            contextChapterIndexes = anchors.map { it.index }.toSet()
                        )
                    )
                )
            }
            val seqBefore = model.cacheStats()
            val seqT0 = System.currentTimeMillis()
            val seqOut = parallelMapChunked(seqCases, workers) { s -> s to validatorThreadLocal.get().validate(s.request) }
            println("=== WIDESPAN_VALIDATOR_SEQUENCE_EVAL ===")
            printSequenceReport(seqOut, System.currentTimeMillis() - seqT0, model.cacheStats().deltaSince(seqBefore))

            var pairedClean = 0; var cleanGenuine = 0; var cleanWrong = 0; var cleanUndec = 0
            var cleanFpRescued = 0; var cleanSuspRescued = 0
            var pairedWrong = 0; var wrongConfWrong = 0; var wrongConfGen = 0; var wrongUndec = 0
            var wrongFnRescued = 0; var wrongSuspRescued = 0
            var pairedSplice = 0; var spliceConfWrong = 0; var spliceConfGen = 0; var spliceUndec = 0
            var spliceFnRescued = 0; var spliceSuspRescued = 0
            var hybridTp = 0; var hybridFp = 0; var hybridFn = 0; var hybridTn = 0

            for ((c, r) in outcomes) {
                val b = c.book
                if (b.altSourceName.isNullOrBlank() || b.altChapters.isEmpty()) continue
                val alt = b.altChapters.firstOrNull { it.index == c.tailChapter.index } ?: continue
                val (castProf, salProf) = bookProfiles.getValue(b)
                val primaryHost = V8CrossSourceVerifier.normalizeHost(b.sourceUrl)
                val altHost = V8CrossSourceVerifier.normalizeHost(b.altSourceUrl.orEmpty())
                val spliceOffsetArg = if (c.kind.startsWith("SPLICE")) {
                    r.offset ?: c.spliceCutOffset
                } else {
                    r.offset?.takeIf { r.status != V8PsbmtStatus.NORMAL && r.type == V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT }
                }
                val cs = V8CrossSourceVerifier.verify(
                    primaryHost = primaryHost,
                    primaryTitle = c.input.current.title,
                    primaryContent = c.input.current.text,
                    alternateCandidates = listOf(V8CrossSourceCandidate(altHost, alt.title, alt.text)),
                    bookCastProfile = castProf,
                    bookSalientProfile = salProf,
                    suspectSpliceOffset = spliceOffsetArg
                )

                val hybridWrong = when (cs.verdict) {
                    V8CrossSourceVerdict.CONFIRMED_GENUINE -> false
                    V8CrossSourceVerdict.CONFIRMED_WRONG -> true
                    V8CrossSourceVerdict.UNDECIDED -> r.status == V8PsbmtStatus.WRONG_CONFIRMED
                }
                if (c.expectedWrong && hybridWrong) hybridTp++
                else if (!c.expectedWrong && hybridWrong) hybridFp++
                else if (c.expectedWrong && !hybridWrong) hybridFn++
                else hybridTn++

                when {
                    !c.expectedWrong -> {
                        pairedClean++
                        when (cs.verdict) {
                            V8CrossSourceVerdict.CONFIRMED_GENUINE -> {
                                cleanGenuine++
                                if (r.status == V8PsbmtStatus.WRONG_CONFIRMED) cleanFpRescued++
                                if (r.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED) cleanSuspRescued++
                            }
                            V8CrossSourceVerdict.CONFIRMED_WRONG -> cleanWrong++
                            V8CrossSourceVerdict.UNDECIDED -> cleanUndec++
                        }
                    }
                    c.kind.startsWith("WRONG") -> {
                        pairedWrong++
                        when (cs.verdict) {
                            V8CrossSourceVerdict.CONFIRMED_WRONG -> {
                                wrongConfWrong++
                                if (r.status == V8PsbmtStatus.NORMAL) wrongFnRescued++
                                if (r.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED) wrongSuspRescued++
                            }
                            V8CrossSourceVerdict.CONFIRMED_GENUINE -> wrongConfGen++
                            V8CrossSourceVerdict.UNDECIDED -> wrongUndec++
                        }
                    }
                    else -> {
                        pairedSplice++
                        when (cs.verdict) {
                            V8CrossSourceVerdict.CONFIRMED_WRONG -> {
                                spliceConfWrong++
                                if (r.status == V8PsbmtStatus.NORMAL) spliceFnRescued++
                                if (r.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED) spliceSuspRescued++
                            }
                            V8CrossSourceVerdict.CONFIRMED_GENUINE -> spliceConfGen++
                            V8CrossSourceVerdict.UNDECIDED -> spliceUndec++
                        }
                    }
                }
            }
            val hp = if (hybridTp + hybridFp > 0) hybridTp.toDouble() / (hybridTp + hybridFp) else 1.0
            val hr = if (hybridTp + hybridFn > 0) hybridTp.toDouble() / (hybridTp + hybridFn) else 1.0
            val hf1 = if (hp + hr > 0) 2 * hp * hr / (hp + hr) else 0.0
            val hfpr = if (hybridFp + hybridTn > 0) hybridFp.toDouble() / (hybridFp + hybridTn) else 0.0
            println("=== WIDESPAN_CROSS_SOURCE_CONSENSUS ===")
            println("  PAIRED_CLEAN   n=$pairedClean CONFIRMED_GENUINE=$cleanGenuine CONFIRMED_WRONG=$cleanWrong UNDECIDED=$cleanUndec | singleFP_rescued=$cleanFpRescued singleSUSPECT_rescued=$cleanSuspRescued")
            println("  PAIRED_WRONG   n=$pairedWrong CONFIRMED_WRONG=$wrongConfWrong CONFIRMED_GENUINE=$wrongConfGen UNDECIDED=$wrongUndec | singleFN_rescued=$wrongFnRescued singleSUSPECT_rescued=$wrongSuspRescued")
            println("  PAIRED_SPLICE  n=$pairedSplice CONFIRMED_WRONG=$spliceConfWrong CONFIRMED_GENUINE=$spliceConfGen UNDECIDED=$spliceUndec | singleFN_rescued=$spliceFnRescued singleSUSPECT_rescued=$spliceSuspRescued")
            println(String.format(Locale.ROOT, "  HYBRID_PAIRED_SUMMARY    TP=%3d FP=%3d FN=%3d TN=%3d P=%.4f R=%.4f F1=%.4f FPR=%.4f", hybridTp, hybridFp, hybridFn, hybridTn, hp, hr, hf1, hfpr))
        }
        println("=== V8_WIDESPAN_EVAL_END ===")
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

    private fun normalizeFetchTitle(raw: String): String =
        raw.replace(Regex("[（(].*"), "").trim()

    private fun writeTextAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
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

    private fun md5Hex(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun sourceHostKey(sourceUrl: String): String {
        val cleaned = sourceUrl.substringBefore("#").trim()
        val asciiMatch = Regex("""^https?://([A-Za-z0-9.\-]+)""", RegexOption.IGNORE_CASE).find(cleaned)
        return asciiMatch?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            ?: runCatching { URI.create(cleaned).host?.lowercase(Locale.ROOT) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            ?: cleaned
    }

    private fun baseSourceHost(url: String): String =
        sourceHostKey(url)
            .removePrefix("www.")
            .removePrefix("m.")
            .removePrefix("wap.")

    @Test
    fun fetchRealNovelCorpusWhenRequested() {
        val outPath = System.getenv("V8_BGE_FETCH_CORPUS")
        assumeTrue("set V8_BGE_FETCH_CORPUS=/path/to/corpus.json to fetch corpus", !outPath.isNullOrBlank())

        val targetBooks = (System.getenv("V8_BGE_FETCH_TARGET_BOOKS")?.toIntOrNull() ?: 22).coerceAtLeast(1)
        val targetChapters = (System.getenv("V8_BGE_FETCH_CHAPTERS")?.toIntOrNull() ?: 28).coerceAtLeast(15)
        val fetchWorkers = (System.getenv("V8_BGE_FETCH_WORKERS")?.toIntOrNull() ?: 1).coerceIn(1, 24)
        val candidatesPath = System.getenv("V8_BGE_FETCH_CANDIDATES")
        val anomaliesPath = System.getenv("V8_BGE_FETCH_ANOMALIES")
        val outFile = File(outPath!!)

        val sourceAsset = listOf(
            File("app/src/main/assets/source-engine/book-sources.json"),
            File("../app/src/main/assets/source-engine/book-sources.json")
        ).first { it.isFile }
        val imported = (LegadoSourceImporter().importJson(sourceAsset.readText(Charsets.UTF_8)) as EngineResult.Success).value
        val preferredHosts = listOf(
            "kk169.net", "kxwx.org", "luoxiadushu.com", "sangshixs.com",
            "qiqixs.net", "4xiaoshuo.info", "ymxshuwu.com", "xs177.com",
            "jiugangbi.com", "shenhuazhihou.com", "shuhaige.net", "wxscs.com",
            "cxbz958.info", "duwanjuan.com", "tycqxs.com",
            "cxzz958.com", "cxzz.com", "m.2kk.la"
        )
        val searchableHttpSources = imported.sources.filter { s ->
            s.enabled &&
                (s.sourceUrl.startsWith("http://", ignoreCase = true) || s.sourceUrl.startsWith("https://", ignoreCase = true)) &&
                !s.searchUrl.isNullOrBlank() &&
                s.ruleSearch.rules.containsKey("bookList")
        }
        val preferredSources = searchableHttpSources.filter { s -> preferredHosts.any { h -> s.sourceUrl.contains(h) } }
        val extraSources = searchableHttpSources
            .filter { s -> preferredHosts.none { h -> s.sourceUrl.contains(h) } }
            .take(if (targetBooks > 30) 25 else 20)
        val rawCandidateSources = preferredSources + extraSources

        val deadSourceUrls = ConcurrentHashMap.newKeySet<String>()
        val deadConsecutive = ConcurrentHashMap<String, AtomicInteger>()

        // Fast startup source health probe (parallel, 4s timeout) to rank fast healthy mirrors first.
        data class ProbeStat(
            val source: BookSource,
            val hitCount: Int,
            val succeeded: Boolean,
            val isPreferred: Boolean,
            val elapsedMs: Long
        )
        val probeHttpFetcher = JvmHttpFetcher(connectTimeoutSeconds = 3L, requestTimeoutSeconds = 4L)
        val probeEngineLocal = ThreadLocal.withInitial { LegadoSourceEngine(probeHttpFetcher) }
        val probePool = Executors.newFixedThreadPool(16)
        val probeStartedAt = System.currentTimeMillis()
        val probeFutures = rawCandidateSources.map { src ->
            probePool.submit<ProbeStat> {
                val t0 = System.currentTimeMillis()
                val engine = probeEngineLocal.get()
                val res1 = runCatching { engine.search(listOf(src), "凡人修仙传", maxSources = 1) }.getOrNull()
                val rep1 = (res1 as? EngineResult.Success)?.value
                var attemptOk = rep1?.attempts?.firstOrNull()?.success == true
                var hits = rep1?.books?.size ?: 0
                if (attemptOk && hits == 0 && (System.currentTimeMillis() - t0) < 2_000L) {
                    val res2 = runCatching { engine.search(listOf(src), "知否知否应是绿肥红瘦", maxSources = 1) }.getOrNull()
                    val rep2 = (res2 as? EngineResult.Success)?.value
                    if (rep2?.attempts?.firstOrNull()?.success == true) {
                        hits += rep2.books.size
                    }
                }
                val elapsed = System.currentTimeMillis() - t0
                val isPref = preferredHosts.any { h -> src.sourceUrl.contains(h) }
                if (!attemptOk) {
                    deadConsecutive.computeIfAbsent(src.sourceUrl) { AtomicInteger(0) }.addAndGet(2)
                }
                ProbeStat(src, hits, attemptOk, isPref, elapsed)
            }
        }
        probePool.shutdown()
        probePool.awaitTermination(9, TimeUnit.SECONDS)
        val probeStats = probeFutures.mapIndexed { idx, f ->
            runCatching { f.get(200, TimeUnit.MILLISECONDS) }.getOrElse {
                val src = rawCandidateSources[idx]
                deadConsecutive.computeIfAbsent(src.sourceUrl) { AtomicInteger(0) }.addAndGet(2)
                ProbeStat(src, 0, false, preferredHosts.any { h -> src.sourceUrl.contains(h) }, 4_500L)
            }
        }
        probePool.shutdownNow()
        val healthyHitCount = probeStats.count { it.hitCount > 0 }
        val sortedProbe = probeStats.sortedWith(
            compareByDescending<ProbeStat> { it.hitCount > 0 }
                .thenByDescending { it.succeeded }
                .thenByDescending { it.isPreferred }
                .thenBy { it.elapsedMs }
        )
        val bookSources = if (healthyHitCount >= 8) {
            (sortedProbe.filter { it.hitCount > 0 } +
                sortedProbe.filter { it.hitCount == 0 && it.succeeded && it.isPreferred }.take(8))
                .map { it.source }
        } else {
            sortedProbe.map { it.source }
        }
        println(
            "SOURCE_PROBE raw=${probeStats.size} active=${bookSources.size} healthyHits=$healthyHitCount elapsedMs=${System.currentTimeMillis() - probeStartedAt} " +
                "top=" + sortedProbe.filter { it.succeeded }.take(12)
                .joinToString(", ") { "${it.source.sourceName}(hits=${it.hitCount},${it.elapsedMs}ms)" }
        )

        val sharedHttpFetcher = JvmHttpFetcher(connectTimeoutSeconds = 4L, requestTimeoutSeconds = 6L)
        val engineLocal = ThreadLocal.withInitial { LegadoSourceEngine(sharedHttpFetcher) }
        val defaultTargets = listOf(
            "叩问仙道" to "xianxia",
            "凡人修仙传" to "xianxia",
            "诛仙" to "xianxia",
            "诡秘之主" to "western_fantasy",
            "三体" to "scifi",
            "我在精神病院学斩神" to "urban_supernatural",
            "青山" to "modern_romance",
            "夜无疆" to "eastern_fantasy",
            "牧神记" to "eastern_fantasy",
            "大奉打更人" to "eastern_fantasy",
            "斗破苍穹" to "eastern_fantasy",
            "放开那个女巫" to "western_fantasy",
            "黎明之剑" to "western_fantasy",
            "吞噬星空" to "scifi",
            "深空彼岸" to "scifi",
            "大王饶命" to "urban",
            "我真没想重生啊" to "urban",
            "偷偷藏不住" to "modern_romance",
            "难哄" to "modern_romance",
            "知否知否应是绿肥红瘦" to "ancient_romance",
            "嫡嫁千金" to "ancient_romance",
            "庶女攻略" to "ancient_romance",
            "庆余年" to "historical",
            "赘婿" to "historical",
            "绍宋" to "historical",
            "盗墓笔记" to "mystery_horror",
            "鬼吹灯" to "mystery_horror",
            "道诡异仙" to "mystery_horror",
            "十日终焉" to "mystery_horror",
            "全职高手" to "game_esports",
            "超神机械师" to "game_esports",
            "亏成首富从游戏开始" to "game_esports",
            "雪中悍刀行" to "wuxia"
        )
        val defaultGenreQuota = mapOf(
            "xianxia" to 3,
            "eastern_fantasy" to 3,
            "western_fantasy" to 2,
            "scifi" to 2,
            "urban_supernatural" to 1,
            "urban" to 2,
            "modern_romance" to 2,
            "ancient_romance" to 2,
            "historical" to 2,
            "mystery_horror" to 3,
            "game_esports" to 2,
            "wuxia" to 2
        )

        val candidateCfg = candidatesPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }?.let { file ->
            gson.fromJson(file.readText(Charsets.UTF_8), CandidateCorpusConfig::class.java)
        }
        val targets = candidateCfg?.candidates
            ?.filter { it.title.isNotBlank() && it.genre.isNotBlank() }
            ?.map { it.title.trim() to it.genre.trim() }
            ?.takeIf { it.isNotEmpty() }
            ?: defaultTargets
        val genreQuota = candidateCfg?.quotas?.takeIf { it.isNotEmpty() } ?: defaultGenreQuota
        println("FETCH_CONFIG targetBooks=$targetBooks targetChapters=$targetChapters workers=$fetchWorkers candidates=${targets.size} quotas=${genreQuota.values.sum()}")

        val fetchedBooks = ArrayList<CorpusBook>()
        val basePath = System.getenv("V8_BGE_FETCH_BASE") ?: System.getProperty("v8BgeFetchBase")
        if (!basePath.isNullOrBlank() && File(basePath).isFile) {
            val baseData = gson.fromJson(File(basePath).readText(Charsets.UTF_8), CorpusData::class.java)
            fetchedBooks.addAll(baseData.books)
            println("Preloaded ${fetchedBooks.size} base books from $basePath")
        }
        val existingTitles = fetchedBooks.mapTo(HashSet()) { normalizeFetchTitle(it.title) }
        val genreCounts = HashMap<String, Int>()
        fetchedBooks.forEach { genreCounts[it.genre] = (genreCounts[it.genre] ?: 0) + 1 }

        val badMarkers = listOf(
            "access denied", "cloudflare", "<html", "<script",
            "404 not found", "请开启javascript", "正在加载", "转码失败"
        )
        val noticeTitleRegex = Regex(
            "(?:^序(?:言|章|曲|幕|[一二三四五六七八九十\\d]+)?(?:[\\s:：\\-—·，,]|$)|(?:^|[\\s·:：\\-—【\\[])(?:自序|代序|前序|总序|序言|序章|序[一二三四五六七八九十\\d]*)(?:$|[\\s·:：\\-—】\\]])|楔子|感言|请假|通知|公告|简介|人物|设定|目录|活动|VIP|推书|单章|番外说明|后记|新书|道歉|抱歉|求票|月票|中奖|致谢|完本|终章感言)",
            RegexOption.IGNORE_CASE
        )
        val noticeStartRegex = Regex("^(?:各位书友|今天请假|抱歉今天|本月总结|求个月票)")

        val sourceSemaphores = ConcurrentHashMap<String, Semaphore>()
        fun <T> withSourcePermit(sourceUrl: String, block: () -> T): T {
            val sem = sourceSemaphores.computeIfAbsent(sourceHostKey(sourceUrl)) { Semaphore(2) }
            if (!sem.tryAcquire(12, TimeUnit.SECONDS)) {
                throw IllegalStateException("Semaphore timeout for $sourceUrl")
            }
            return try {
                block()
            } finally {
                sem.release()
            }
        }

        val liveAnomalies = CopyOnWriteArrayList<LiveFetchAnomaly>()
        val stateLock = Any()
        val ioLock = Any()
        val newlyFetched = AtomicInteger(0)
        val chapterPool = Executors.newFixedThreadPool((fetchWorkers * 3).coerceIn(4, 36))
        val minTocSize = if (targetBooks > 30) 30 else 25

        fun tryFetchBook(title: String, genre: String): CorpusBook? {
            val engine = engineLocal.get()
            for (src in bookSources) {
                if (src.sourceUrl in deadSourceUrls) continue
                val searchRes = runCatching {
                    withSourcePermit(src.sourceUrl) { engine.search(listOf(src), title, maxSources = 1) }
                }.getOrNull()
                val searchReport = (searchRes as? EngineResult.Success)?.value
                val searchOk = searchReport?.attempts?.firstOrNull()?.success == true
                if (!searchOk) {
                    val failCount = deadConsecutive.computeIfAbsent(src.sourceUrl) { AtomicInteger(0) }.incrementAndGet()
                    if (failCount >= 4 && deadSourceUrls.add(src.sourceUrl)) {
                        println("[SOURCE_DEAD] ${src.sourceName} (${src.sourceUrl}) after $failCount failures")
                    }
                    continue
                }
                deadConsecutive[src.sourceUrl]?.set(0)

                val match = searchReport?.books
                    ?.firstOrNull { b -> normalizeFetchTitle(b.name) == title }
                    ?: continue
                val detailRes = runCatching {
                    withSourcePermit(src.sourceUrl) { engine.getBookDetail(match) }
                }.getOrNull()
                val detailed = (detailRes as? EngineResult.Success)?.value ?: continue
                val tocRes = runCatching {
                    withSourcePermit(src.sourceUrl) { engine.getChapterList(detailed) }
                }.getOrNull()
                val toc = (tocRes as? EngineResult.Success)?.value.orEmpty()
                if (toc.size < minTocSize) continue

                val startIdx = if (src.sourceUrl.contains("kxwx.org")) {
                    9.coerceAtMost(toc.lastIndex)
                } else {
                    4.coerceAtMost(toc.lastIndex)
                }

                val candidateIndices = ArrayList<Int>()
                val startCap = if (targetChapters >= 24) 22 else targetChapters + 5
                for (i in startIdx until toc.size) {
                    if (candidateIndices.size >= startCap) break
                    if (!noticeTitleRegex.containsMatchIn(toc[i].name)) {
                        candidateIndices.add(i)
                    }
                }
                if (targetChapters >= 24 && toc.size >= 90) {
                    val farStart = minOf(toc.size - 8, maxOf(45, toc.size / 2))
                    for (i in farStart until minOf(farStart + 6, toc.size)) {
                        if (i !in candidateIndices && !noticeTitleRegex.containsMatchIn(toc[i].name)) {
                            candidateIndices.add(i)
                        }
                    }
                }
                if (candidateIndices.size < 15) continue

                val futures = candidateIndices.map { idx ->
                    chapterPool.submit<CorpusChapter?> {
                        val ch = toc[idx]
                        if (noticeTitleRegex.containsMatchIn(ch.name)) return@submit null
                        val contentRes = runCatching {
                            withSourcePermit(src.sourceUrl) { engine.getCleanContent(ch) }
                        }.getOrNull()
                        val text = (contentRes as? EngineResult.Success)?.value?.cleanedContent?.trim().orEmpty()
                        val lower = text.lowercase(Locale.ROOT)
                        val valid = text.length >= 600 &&
                            !text.contains('\ufffd') &&
                            !noticeStartRegex.containsMatchIn(text) &&
                            badMarkers.none { marker -> lower.contains(marker) }
                        if (valid) {
                            CorpusChapter(index = ch.index, title = ch.name, text = text)
                        } else {
                            null
                        }
                    }
                }
                val deadline = System.currentTimeMillis() + 45_000L
                val rawFetched = futures.mapNotNull { fut ->
                    val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(150L)
                    runCatching { fut.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()
                }.sortedBy { it.index }
                futures.forEach { if (!it.isDone) it.cancel(true) }

                // Intra-book exact MD5 + 480-char suffix/prefix duplicate removal
                val seenMd5 = HashMap<String, CorpusChapter>()
                val seenSuffix = HashMap<String, CorpusChapter>()
                val seenPrefix = HashMap<String, CorpusChapter>()
                val dedupedChapters = ArrayList<CorpusChapter>(rawFetched.size)
                for (ch in rawFetched) {
                    val bodyMd5 = md5Hex(ch.text)
                    val suffix = if (ch.text.length >= 600) ch.text.takeLast(480) else null
                    val prefix = if (ch.text.length >= 600) ch.text.take(480) else null
                    val exactMatch = seenMd5[bodyMd5]
                    val suffixMatch = if (suffix != null) seenSuffix[suffix] else null
                    val prefixMatch = if (prefix != null) seenPrefix[prefix] else null
                    when {
                        exactMatch != null -> liveAnomalies.add(
                            LiveFetchAnomaly(title, genre, src.sourceName, "exact_md5_duplicate", exactMatch.index, exactMatch.title, ch.index, ch.title, ch.text.length)
                        )
                        suffixMatch != null -> liveAnomalies.add(
                            LiveFetchAnomaly(title, genre, src.sourceName, "suffix_480_duplicate", suffixMatch.index, suffixMatch.title, ch.index, ch.title, ch.text.length)
                        )
                        prefixMatch != null -> liveAnomalies.add(
                            LiveFetchAnomaly(title, genre, src.sourceName, "prefix_480_duplicate", prefixMatch.index, prefixMatch.title, ch.index, ch.title, ch.text.length)
                        )
                        else -> {
                            seenMd5[bodyMd5] = ch
                            if (suffix != null) seenSuffix[suffix] = ch
                            if (prefix != null) seenPrefix[prefix] = ch
                            dedupedChapters.add(ch)
                        }
                    }
                }

                val finalChapters = if (targetChapters < 24 && dedupedChapters.size > targetChapters) {
                    dedupedChapters.take(targetChapters)
                } else {
                    dedupedChapters
                }
                val candidateBook = CorpusBook(
                    title = title,
                    author = match.author,
                    genre = genre,
                    source = src.sourceName,
                    totalToc = toc.size,
                    chapters = finalChapters
                )
                val contig = contiguousWindow(candidateBook).size
                if (contig >= 15 && finalChapters.size >= 15) {
                    println("[FETCH_OK] $title [$genre] via ${src.sourceName}: ${finalChapters.size} chapters (contig=$contig, toc=${toc.size})")
                    return candidateBook
                } else {
                    println("[FETCH_MISS_CH] $title via ${src.sourceName}: toc=${toc.size}, clean=${finalChapters.size}, contig=$contig")
                }
            }
            println("[FETCH_SKIP] $title [$genre]")
            return null
        }

        fun runPass(passTargets: List<Pair<String, String>>, genreSlack: Int, passName: String): List<Pair<String, String>> {
            val skippedForQuota = CopyOnWriteArrayList<Pair<String, String>>()
            val cursor = AtomicInteger(0)
            val bookPool = Executors.newFixedThreadPool(fetchWorkers)
            val workerTasks = (0 until fetchWorkers).map {
                bookPool.submit {
                    while (true) {
                        val idx = cursor.getAndIncrement()
                        if (idx >= passTargets.size) break
                        val (title, genre) = passTargets[idx]
                        val normTitle = normalizeFetchTitle(title)
                        val shouldTry = synchronized(stateLock) {
                            when {
                                fetchedBooks.size >= targetBooks -> false
                                normTitle in existingTitles -> false
                                (genreCounts[genre] ?: 0) >= (genreQuota[genre] ?: 2) + genreSlack -> {
                                    skippedForQuota.add(title to genre)
                                    false
                                }
                                else -> true
                            }
                        }
                        if (!shouldTry) continue

                        val chosen = tryFetchBook(title, genre) ?: continue
                        var checkpointSnapshot: List<CorpusBook>? = null
                        var committedCount = 0
                        synchronized(stateLock) {
                            val cap = (genreQuota[genre] ?: 2) + genreSlack
                            if (fetchedBooks.size < targetBooks &&
                                normTitle !in existingTitles &&
                                (genreCounts[genre] ?: 0) < cap
                            ) {
                                fetchedBooks.add(chosen)
                                existingTitles.add(normTitle)
                                genreCounts[genre] = (genreCounts[genre] ?: 0) + 1
                                committedCount = newlyFetched.incrementAndGet()
                                if (committedCount % 10 == 0) {
                                    checkpointSnapshot = fetchedBooks.toList()
                                }
                            }
                        }
                        if (checkpointSnapshot != null) {
                            synchronized(ioLock) {
                                writeTextAtomic(outFile, gson.toJson(CorpusData(checkpointSnapshot!!)))
                                println("[CHECKPOINT] saved ${checkpointSnapshot!!.size} books (newlyFetched=$committedCount) -> ${outFile.name}")
                            }
                        }
                    }
                }
            }
            bookPool.shutdown()
            workerTasks.forEach { it.get() }
            println("PASS_DONE[$passName] totalBooks=${fetchedBooks.size}/$targetBooks skippedForQuota=${skippedForQuota.size} genres=$genreCounts")
            return skippedForQuota.toList()
        }

        try {
            val skippedByQuota = runPass(targets, genreSlack = 0, passName = "QUOTA")
            val currentTotal = synchronized(stateLock) { fetchedBooks.size }
            if (currentTotal < targetBooks && skippedByQuota.isNotEmpty()) {
                runPass(skippedByQuota, genreSlack = 4, passName = "SPILLOVER")
            }
        } finally {
            chapterPool.shutdownNow()
        }

        synchronized(ioLock) {
            writeTextAtomic(outFile, gson.toJson(CorpusData(fetchedBooks)))
            if (!anomaliesPath.isNullOrBlank()) {
                val anomFile = File(anomaliesPath)
                writeTextAtomic(
                    anomFile,
                    gson.toJson(
                        LiveFetchAnomalyReport(
                            outputCorpus = outFile.absolutePath,
                            totalAnomalies = liveAnomalies.size,
                            anomalies = liveAnomalies.toList()
                        )
                    )
                )
                println("SAVED_ANOMALIES ${liveAnomalies.size} -> ${anomFile.absolutePath}")
            }
        }
        println("SAVED ${fetchedBooks.size} books, ${fetchedBooks.sumOf { it.chapters.size }} chapters to ${outFile.absolutePath}")
        assertTrue("need at least 6 real books fetched, got ${fetchedBooks.size}", fetchedBooks.size >= 6)
    }

    @Test
    fun fetchWideSpanMultiSourceCorpusWhenRequested() {
        val outPath = System.getenv("V8_BGE_FETCH_WIDESPAN")
            ?: System.getProperty("v8BgeFetchWidespan")
        assumeTrue(
            "set V8_BGE_FETCH_WIDESPAN=/path/to/corpus_widespan_40.json to fetch wide-span corpus",
            !outPath.isNullOrBlank()
        )
        val outFile = File(outPath!!)
        val targetBooks = (System.getenv("V8_BGE_FETCH_TARGET_BOOKS")?.toIntOrNull() ?: 40).coerceAtLeast(1)
        val fetchWorkers = (System.getenv("V8_BGE_FETCH_WORKERS")?.toIntOrNull() ?: 8).coerceIn(1, 16)
        val candidatesPath = System.getenv("V8_BGE_FETCH_WIDESPAN_CANDIDATES")
            ?: System.getenv("V8_BGE_FETCH_CANDIDATES")
            ?: "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/bge_eval/titles_widespan_40_candidates.json"
        val candFile = File(candidatesPath)
        assertTrue("missing wide-span candidates file: ${candFile.absolutePath}", candFile.isFile)
        val candCfg = gson.fromJson(candFile.readText(Charsets.UTF_8), WideSpanCandidateConfig::class.java)
        val targets = candCfg.candidates
            .filter { it.title.isNotBlank() && it.genre.isNotBlank() }
            .distinctBy { normalizeFetchTitle(it.title) }
        assertTrue("need >= 40 wide-span candidates, got ${targets.size}", targets.size >= 40)

        val sourceAsset = listOf(
            File("app/src/main/assets/source-engine/book-sources.json"),
            File("../app/src/main/assets/source-engine/book-sources.json")
        ).first { it.isFile }
        val imported = (LegadoSourceImporter().importJson(sourceAsset.readText(Charsets.UTF_8)) as EngineResult.Success).value
        val preferredHosts = listOf(
            "kk169.net", "kxwx.org", "luoxiadushu.com", "sangshixs.com",
            "qiqixs.net", "4xiaoshuo.info", "ymxshuwu.com", "xs177.com",
            "jiugangbi.com", "shenhuazhihou.com", "shuhaige.net", "wxscs.com",
            "cxbz958.info", "duwanjuan.com", "tycqxs.com",
            "cxzz958.com", "cxzz.com", "m.2kk.la"
        )
        val nsfwMarkers = listOf(
            "🔞", "肉书", "肉肉", "po18", "powenwu", "御宅", "御书屋",
            "海棠", "欲望", "辣肉", "52blxs", "yiyechunxiao", "耽美", "po文学"
        )
        val rawCandidateSources = imported.sources
            .filter { s ->
                s.enabled &&
                    (s.sourceUrl.startsWith("http://", ignoreCase = true) ||
                        s.sourceUrl.startsWith("https://", ignoreCase = true)) &&
                    !s.searchUrl.isNullOrBlank() &&
                    s.ruleSearch.rules.containsKey("bookList") &&
                    nsfwMarkers.none { m ->
                        s.sourceName.contains(m, ignoreCase = true) ||
                            s.sourceUrl.contains(m, ignoreCase = true)
                    }
            }
            // Prefer clean ASCII URLs per host before trailing-comment duplicate entries.
            .sortedWith(
                compareByDescending<BookSource> { s -> preferredHosts.any { h -> s.sourceUrl.contains(h) } }
                    .thenBy { s -> s.sourceUrl.any { ch -> ch.code > 127 } }
            )
            .distinctBy { s -> baseSourceHost(s.sourceUrl) }

        val deadSourceUrls = ConcurrentHashMap.newKeySet<String>()
        val deadConsecutive = ConcurrentHashMap<String, AtomicInteger>()

        data class WideProbeStat(
            val source: BookSource,
            val hitCount: Int,
            val succeeded: Boolean,
            val isPreferred: Boolean,
            val elapsedMs: Long
        )
        val probeHttpFetcher = JvmHttpFetcher(connectTimeoutSeconds = 3L, requestTimeoutSeconds = 4L)
        val probeEngineLocal = ThreadLocal.withInitial { LegadoSourceEngine(probeHttpFetcher) }
        val probePool = Executors.newFixedThreadPool(24)
        val probeStartedAt = System.currentTimeMillis()
        val probeFutures = rawCandidateSources.map { src ->
            probePool.submit<WideProbeStat> {
                val t0 = System.currentTimeMillis()
                val engine = probeEngineLocal.get()
                val res1 = runCatching { engine.search(listOf(src), "凡人修仙传", maxSources = 1) }.getOrNull()
                val rep1 = (res1 as? EngineResult.Success)?.value
                val attemptOk = rep1?.attempts?.firstOrNull()?.success == true
                var hits = rep1?.books?.size ?: 0
                if (attemptOk && hits == 0 && (System.currentTimeMillis() - t0) < 2_000L) {
                    val res2 = runCatching { engine.search(listOf(src), "斗破苍穹", maxSources = 1) }.getOrNull()
                    val rep2 = (res2 as? EngineResult.Success)?.value
                    if (rep2?.attempts?.firstOrNull()?.success == true) {
                        hits += rep2.books.size
                    }
                }
                val elapsed = System.currentTimeMillis() - t0
                val isPref = preferredHosts.any { h -> src.sourceUrl.contains(h) }
                if (!attemptOk) {
                    deadConsecutive.computeIfAbsent(src.sourceUrl) { AtomicInteger(0) }.addAndGet(2)
                }
                WideProbeStat(src, hits, attemptOk, isPref, elapsed)
            }
        }
        probePool.shutdown()
        probePool.awaitTermination(15, TimeUnit.SECONDS)
        val probeStats = probeFutures.mapIndexed { idx, f ->
            runCatching { f.get(200, TimeUnit.MILLISECONDS) }.getOrElse {
                val src = rawCandidateSources[idx]
                deadConsecutive.computeIfAbsent(src.sourceUrl) { AtomicInteger(0) }.addAndGet(2)
                WideProbeStat(src, 0, false, preferredHosts.any { h -> src.sourceUrl.contains(h) }, 4_500L)
            }
        }
        probePool.shutdownNow()
        val sortedProbe = probeStats.sortedWith(
            compareByDescending<WideProbeStat> { it.hitCount > 0 }
                .thenByDescending { it.succeeded }
                .thenByDescending { it.isPreferred }
                .thenBy { it.elapsedMs }
        )
        val bookSources = (
            sortedProbe.filter { it.succeeded && it.hitCount > 0 } +
                sortedProbe.filter { it.succeeded && it.hitCount == 0 && it.isPreferred } +
                sortedProbe.filter { it.succeeded && it.hitCount == 0 && !it.isPreferred }.take(10)
            ).distinctBy { baseSourceHost(it.source.sourceUrl) }
            .map { it.source }
            .ifEmpty { sortedProbe.take(20).map { it.source } }
        println(
            "WIDESPAN_PROBE raw=${probeStats.size} active=${bookSources.size} " +
                "healthyHits=${probeStats.count { it.hitCount > 0 }} elapsedMs=${System.currentTimeMillis() - probeStartedAt} " +
                "top=" + sortedProbe.filter { it.succeeded }.take(15)
                .joinToString(", ") { "${it.source.sourceName}(${baseSourceHost(it.source.sourceUrl)},hits=${it.hitCount},${it.elapsedMs}ms)" }
        )

        val sharedHttpFetcher = JvmHttpFetcher(connectTimeoutSeconds = 4L, requestTimeoutSeconds = 6L)
        val engineLocal = ThreadLocal.withInitial { LegadoSourceEngine(sharedHttpFetcher) }
        val normalizerLocal = ThreadLocal.withInitial { ChapterNormalizer() }
        val badMarkers = listOf(
            "access denied", "cloudflare", "<html", "<script",
            "404 not found", "请开启javascript", "正在加载", "转码失败"
        )
        val noticeTitleRegex = Regex(
            "(?:^序(?:言|章|曲|幕|[一二三四五六七八九十\\d]+)?(?:[\\s:：\\-—·，,]|$)|(?:^|[\\s·:：\\-—【\\[])(?:自序|代序|前序|总序|序言|序章|序[一二三四五六七八九十\\d]*)(?:$|[\\s·:：\\-—】\\]])|楔子|感言|请假|通知|公告|简介|人物|设定|目录|活动|VIP|推书|单章|番外说明|后记|新书|道歉|抱歉|求票|月票|中奖|致谢|完本|终章感言)",
            RegexOption.IGNORE_CASE
        )
        val noticeStartRegex = Regex("^(?:各位书友|今天请假|抱歉今天|本月总结|求个月票)")
        val storyChapterRegex = Regex("""第\s*[零〇一二两三四五六七八九十百千万\d]+\s*[章节回]""")
        val pureVolumeRegex = Regex(
            """^\s*(?:第[零〇一二两三四五六七八九十百千万\d]+[卷集部篇]|卷[零〇一二两三四五六七八九十百千万\d]+)(?:[\s:：\-—·].*)?$"""
        )

        val sourceSemaphores = ConcurrentHashMap<String, Semaphore>()
        fun <T> withHostPermit(url: String, block: () -> T): T {
            val sem = sourceSemaphores.computeIfAbsent(baseSourceHost(url)) { Semaphore(2) }
            if (!sem.tryAcquire(12, TimeUnit.SECONDS)) {
                throw IllegalStateException("Semaphore timeout for $url")
            }
            return try {
                block()
            } finally {
                sem.release()
            }
        }

        fun isValidStoryText(text: String, minLen: Int = 600): Boolean {
            if (text.length < minLen || text.contains('\ufffd')) return false
            if (minLen >= 600 && noticeStartRegex.containsMatchIn(text)) return false
            val lower = text.lowercase(Locale.ROOT)
            return badMarkers.none { marker -> lower.contains(marker) }
        }

        fun isDuplicateBody(
            text: String,
            seenMd5: MutableSet<String>,
            seenSuffix: MutableSet<String>,
            seenPrefix: MutableSet<String>
        ): Boolean {
            val md5 = md5Hex(text)
            val suffix = if (text.length >= 600) text.takeLast(480) else null
            val prefix = if (text.length >= 600) text.take(480) else null
            if (md5 in seenMd5) return true
            if (suffix != null && suffix in seenSuffix) return true
            if (prefix != null && prefix in seenPrefix) return true
            seenMd5.add(md5)
            if (suffix != null) seenSuffix.add(suffix)
            if (prefix != null) seenPrefix.add(prefix)
            return false
        }

        // Skip leading "最新章节" reverse-ordered header blocks (e.g. kxwx.org puts latest 9 chapters at index 0..8).
        fun findStoryStartOffset(toc: List<SourceChapter>): Int {
            val norm = normalizerLocal.get()
            val scanLimit = minOf(25, toc.size)
            var seenHighOrdinal = false
            for (i in 0 until scanLimit) {
                val ord = norm.normalize(toc[i].name).ordinal
                if (ord != null) {
                    if (ord >= 15) seenHighOrdinal = true
                    if (ord in 1..5 && seenHighOrdinal) {
                        return i
                    }
                }
            }
            return 0
        }

        fun buildStoryToc(toc: List<SourceChapter>, minRequiredToc: Int): List<SourceChapter> {
            val offset = findStoryStartOffset(toc)
            val sliced = toc.drop(offset)
            val patternFiltered = sliced.filter { ch ->
                !noticeTitleRegex.containsMatchIn(ch.name) &&
                    storyChapterRegex.containsMatchIn(ch.name) &&
                    !pureVolumeRegex.matches(ch.name.trim())
            }
            val nonNoticeFiltered = sliced.filter { ch ->
                !noticeTitleRegex.containsMatchIn(ch.name) &&
                    !pureVolumeRegex.matches(ch.name.trim())
            }
            return when {
                patternFiltered.size >= minRequiredToc -> patternFiltered
                patternFiltered.size >= 15 && patternFiltered.size >= (sliced.size * 50) / 100 -> patternFiltered
                nonNoticeFiltered.size >= minRequiredToc -> nonNoticeFiltered
                nonNoticeFiltered.size >= 15 -> nonNoticeFiltered
                else -> sliced
            }
        }

        fun titleBodyTokens(displayTitle: String): Set<Char> {
            val body = displayTitle.substringAfter(' ', displayTitle)
                .replace(Regex("""[\s\p{Punct}：:，,。！？!?\-—·]+"""), "")
            return body.toSet()
        }

        data class AltTocEntry(
            val pos: Int,
            val chapter: SourceChapter,
            val norm: NormalizedChapterTitle,
            val posRatio: Double
        )

        fun matchAltEntry(
            primaryTitle: String,
            primaryPosRatio: Double,
            altEntries: List<AltTocEntry>,
            usedAltIndices: Set<Int>
        ): AltTocEntry? {
            val pNorm = normalizerLocal.get().normalize(primaryTitle)
            val pTokens = titleBodyTokens(pNorm.displayTitle)
            if (pNorm.ordinal != null) {
                val ordMatches = altEntries.filter { e ->
                    e.chapter.index !in usedAltIndices && e.norm.ordinal == pNorm.ordinal
                }
                if (ordMatches.isEmpty()) return null
                val scored = ordMatches.maxWithOrNull(
                    compareBy<AltTocEntry> { e ->
                        val eTokens = titleBodyTokens(e.norm.displayTitle)
                        val union = (pTokens union eTokens).size.coerceAtLeast(1)
                        (pTokens intersect eTokens).size.toDouble() / union
                    }.thenBy { e -> -kotlin.math.abs(e.posRatio - primaryPosRatio) }
                ) ?: return null
                val eTokens = titleBodyTokens(scored.norm.displayTitle)
                val overlap = (pTokens intersect eTokens).size
                // Guard against multi-volume ordinal collision across very distant book halves.
                if (ordMatches.size > 1 && overlap == 0 && kotlin.math.abs(scored.posRatio - primaryPosRatio) > 0.35) {
                    return null
                }
                return scored
            }
            if (pNorm.key.length < 2) return null
            return altEntries
                .filter { e -> e.chapter.index !in usedAltIndices && e.norm.key == pNorm.key }
                .minByOrNull { e -> kotlin.math.abs(e.posRatio - primaryPosRatio) }
        }

        val fetchedBooks = ArrayList<WideSpanBook>()
        val basePath = System.getenv("V8_BGE_FETCH_WIDESPAN_BASE")
        if (!basePath.isNullOrBlank() && File(basePath).isFile) {
            val baseData = gson.fromJson(File(basePath).readText(Charsets.UTF_8), WideSpanCorpusData::class.java)
            fetchedBooks.addAll(baseData.books)
            println("Preloaded ${fetchedBooks.size} wide-span base books from $basePath")
        }
        val existingTitles = fetchedBooks.mapTo(HashSet()) { normalizeFetchTitle(it.title) }
        val altCount = AtomicInteger(fetchedBooks.count { !it.altSourceName.isNullOrBlank() })

        val stateLock = Any()
        val ioLock = Any()
        val newlyFetched = AtomicInteger(0)
        val chapterPool = Executors.newFixedThreadPool((fetchWorkers * 4).coerceIn(8, 36))

        fun fetchSingleChapter(src: BookSource, ch: SourceChapter, minLen: Int): CorpusChapter? {
            val engine = engineLocal.get()
            val contentRes = runCatching {
                withHostPermit(src.sourceUrl) { engine.getCleanContent(ch) }
            }.getOrNull()
            val text = (contentRes as? EngineResult.Success)?.value?.cleanedContent?.trim().orEmpty()
            return if (isValidStoryText(text, minLen)) {
                CorpusChapter(index = ch.index, title = ch.name, text = text)
            } else {
                null
            }
        }

        fun resolveBookOnSource(
            src: BookSource,
            title: String
        ): Triple<com.ldp.reader.sourceengine.model.SourceBook, SourceBookDetail, List<SourceChapter>>? {
            if (src.sourceUrl in deadSourceUrls) return null
            val engine = engineLocal.get()
            val searchRes = runCatching {
                withHostPermit(src.sourceUrl) { engine.search(listOf(src), title, maxSources = 1) }
            }.getOrNull()
            val searchReport = (searchRes as? EngineResult.Success)?.value
            val searchOk = searchReport?.attempts?.firstOrNull()?.success == true
            if (!searchOk) {
                val failCount = deadConsecutive.computeIfAbsent(src.sourceUrl) { AtomicInteger(0) }.incrementAndGet()
                if (failCount >= 4 && deadSourceUrls.add(src.sourceUrl)) {
                    println("[SOURCE_DEAD] ${src.sourceName} (${src.sourceUrl}) after $failCount failures")
                }
                return null
            }
            deadConsecutive[src.sourceUrl]?.set(0)
            val normTarget = normalizeFetchTitle(title)
            val match = searchReport?.books
                ?.firstOrNull { b -> normalizeFetchTitle(b.name) == normTarget }
                ?: return null
            val detailRes = runCatching {
                withHostPermit(src.sourceUrl) { engine.getBookDetail(match) }
            }.getOrNull()
            val detailed = (detailRes as? EngineResult.Success)?.value ?: return null
            val tocRes = runCatching {
                withHostPermit(src.sourceUrl) { engine.getChapterList(detailed) }
            }.getOrNull()
            val toc = (tocRes as? EngineResult.Success)?.value.orEmpty()
            if (toc.size < 15) return null
            return Triple(match, detailed, toc)
        }

        fun tryFetchWideSpanBook(entry: WideSpanCandidateEntry, checkAlt: Boolean): WideSpanBook? {
            val title = entry.title.trim()
            val genre = entry.genre.trim()
            val allowShortToc = title == "三体" || title == "天龙八部"
            val minRequiredToc = if (allowShortToc) 15 else 120
            val anchorFractions = listOf(0.03, 0.07, 0.12, 0.17, 0.22, 0.28, 0.34, 0.40, 0.45, 0.50, 0.53, 0.55)

            for (src in bookSources) {
                val (match, detailed, toc) = resolveBookOnSource(src, title) ?: continue
                if (toc.size < minRequiredToc) continue
                val storyToc = buildStoryToc(toc, minRequiredToc)
                if (storyToc.size < minRequiredToc) continue

                val anchorMaxPos = if (storyToc.size < 30) maxOf(0, storyToc.size - 11) else storyToc.lastIndex
                val anchorPositions = anchorFractions
                    .map { f -> ((storyToc.size - 1) * f).toInt().coerceIn(0, anchorMaxPos) }
                    .distinct()
                val anchorLastPos = anchorPositions.lastOrNull() ?: continue
                val rawTailStart = minOf(
                    maxOf(0, storyToc.size - 15),
                    maxOf(
                        (storyToc.size * 65) / 100,
                        minOf(storyToc.size - 10, maxOf(anchorLastPos + 20, storyToc.size - 12))
                    )
                )
                val tailStart = if (storyToc.size < 30) {
                    maxOf(anchorLastPos + 1, minOf(rawTailStart, maxOf(0, storyToc.size - 10)))
                } else {
                    maxOf(anchorLastPos + 1, rawTailStart)
                }.coerceIn(0, maxOf(0, storyToc.size - 10))
                if (tailStart <= anchorLastPos || storyToc.size - tailStart < 10) continue

                val rawFrontFutures = toc.take(4).map { ch ->
                    chapterPool.submit<CorpusChapter?> { fetchSingleChapter(src, ch, minLen = 1) }
                }
                val anchorFutures = anchorPositions.map { pos ->
                    pos to chapterPool.submit<CorpusChapter?> {
                        val primary = fetchSingleChapter(src, storyToc[pos], minLen = 600)
                        if (primary != null) {
                            primary
                        } else if (pos + 1 < tailStart && (pos + 1) !in anchorPositions &&
                            !noticeTitleRegex.containsMatchIn(storyToc[pos + 1].name)
                        ) {
                            fetchSingleChapter(src, storyToc[pos + 1], minLen = 600)
                        } else {
                            null
                        }
                    }
                }
                val tailEnd = minOf(storyToc.size, tailStart + 15)
                val tailFutures = (tailStart until tailEnd).map { pos ->
                    pos to chapterPool.submit<CorpusChapter?> {
                        if (noticeTitleRegex.containsMatchIn(storyToc[pos].name)) return@submit null
                        fetchSingleChapter(src, storyToc[pos], minLen = 600)
                    }
                }

                val deadline = System.currentTimeMillis() + 55_000L
                fun <T> awaitFuture(fut: java.util.concurrent.Future<T>): T? {
                    val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(150L)
                    return runCatching { fut.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()
                }
                val rawFront = rawFrontFutures.mapNotNull(::awaitFuture).sortedBy { it.index }
                rawFrontFutures.forEach { if (!it.isDone) it.cancel(true) }

                val seenMd5 = HashSet<String>()
                val seenSuffix = HashSet<String>()
                val seenPrefix = HashSet<String>()
                val anchors = ArrayList<CorpusChapter>(anchorPositions.size)
                val anchorStoryPosByIndex = HashMap<Int, Int>()
                for ((pos, fut) in anchorFutures) {
                    val ch = awaitFuture(fut)
                    if (ch != null && !isDuplicateBody(ch.text, seenMd5, seenSuffix, seenPrefix)) {
                        anchors.add(ch)
                        anchorStoryPosByIndex[ch.index] = pos
                    }
                }
                anchorFutures.forEach { (_, fut) -> if (!fut.isDone) fut.cancel(true) }

                val minAnchorsRequired = if (storyToc.size < 30) 5 else 10
                if (anchors.size < minAnchorsRequired) {
                    println("[WIDESPAN_MISS] $title via ${src.sourceName}: anchors=${anchors.size} < $minAnchorsRequired")
                    continue
                }

                val tailFetched = ArrayList<Pair<Int, CorpusChapter>>()
                val tailStoryPosByIndex = HashMap<Int, Int>()
                for ((pos, fut) in tailFutures) {
                    val ch = awaitFuture(fut)
                    if (ch != null &&
                        ch.index > anchors.last().index &&
                        !isDuplicateBody(ch.text, seenMd5, seenSuffix, seenPrefix)
                    ) {
                        tailFetched.add(pos to ch)
                        tailStoryPosByIndex[ch.index] = pos
                    }
                }
                tailFutures.forEach { (_, fut) -> if (!fut.isDone) fut.cancel(true) }

                // Pick the first contiguous run of 10 clean chapters in tailFetched.
                var tailRun = ArrayList<CorpusChapter>()
                for (item in tailFetched) {
                    if (tailRun.isEmpty() || item.second.index - tailRun.last().index <= 2) {
                        tailRun.add(item.second)
                        if (tailRun.size == 10) break
                    } else {
                        tailRun = arrayListOf(item.second)
                    }
                }
                if (tailRun.size < 10) {
                    println("[WIDESPAN_MISS] $title via ${src.sourceName}: tail=${tailRun.size} < 10 (toc=${toc.size})")
                    continue
                }
                val tail = tailRun.toList()

                // Optionally resolve a different-host altSource matching >= 2 anchors and >= 3 tail chapters.
                var altSourceName: String? = null
                var altSourceUrl: String? = null
                var altChapters: List<AltCorpusChapter> = emptyList()
                if (checkAlt) {
                    val primaryHost = baseSourceHost(src.sourceUrl)
                    val primaryTocHost = baseSourceHost(detailed.tocUrl)
                    val altCandidateSources = bookSources
                        .filter { alt ->
                            baseSourceHost(alt.sourceUrl) != primaryHost &&
                                alt.sourceName != src.sourceName &&
                                alt.sourceUrl !in deadSourceUrls
                        }
                        .take(14)
                    for (altSrc in altCandidateSources) {
                        val (_, altDetail, altToc) = resolveBookOnSource(altSrc, title) ?: continue
                        if (baseSourceHost(altDetail.tocUrl) == primaryTocHost) continue
                        val altStoryToc = buildStoryToc(altToc, minRequiredToc = 15)
                        if (altStoryToc.size < 15) continue
                        val norm = normalizerLocal.get()
                        val altEntries = altStoryToc.mapIndexed { pos, ch ->
                            AltTocEntry(
                                pos = pos,
                                chapter = ch,
                                norm = norm.normalize(ch.name),
                                posRatio = pos.toDouble() / altStoryToc.size.coerceAtLeast(1)
                            )
                        }
                        val usedAltIdx = HashSet<Int>()
                        val anchorMatches = ArrayList<Pair<CorpusChapter, AltTocEntry>>()
                        for (aCh in anchors) {
                            val pRatio = (anchorStoryPosByIndex[aCh.index] ?: 0).toDouble() / storyToc.size.coerceAtLeast(1)
                            val m = matchAltEntry(aCh.title, pRatio, altEntries, usedAltIdx)
                            if (m != null) {
                                usedAltIdx.add(m.chapter.index)
                                anchorMatches.add(aCh to m)
                            }
                        }
                        val tailMatches = ArrayList<Pair<CorpusChapter, AltTocEntry>>()
                        for (tCh in tail) {
                            val pRatio = (tailStoryPosByIndex[tCh.index] ?: tailStart).toDouble() / storyToc.size.coerceAtLeast(1)
                            val m = matchAltEntry(tCh.title, pRatio, altEntries, usedAltIdx)
                            if (m != null) {
                                usedAltIdx.add(m.chapter.index)
                                tailMatches.add(tCh to m)
                            }
                        }
                        if (anchorMatches.size < 2 || tailMatches.size < 3) continue

                        val toFetchAnchors = anchorMatches.take(4)
                        val toFetchTail = tailMatches.take(6)
                        val altDeadline = System.currentTimeMillis() + 35_000L
                        val altAnchorFuts = toFetchAnchors.map { (pCh, altEntry) ->
                            pCh to altEntry to chapterPool.submit<String?> {
                                fetchSingleChapter(altSrc, altEntry.chapter, minLen = 600)?.text
                            }
                        }
                        val altTailFuts = toFetchTail.map { (pCh, altEntry) ->
                            pCh to altEntry to chapterPool.submit<String?> {
                                fetchSingleChapter(altSrc, altEntry.chapter, minLen = 600)?.text
                            }
                        }
                        val cleanAnchors = ArrayList<AltCorpusChapter>()
                        for ((pair, fut) in altAnchorFuts) {
                            val rem = (altDeadline - System.currentTimeMillis()).coerceAtLeast(150L)
                            val txt = runCatching { fut.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()
                            if (txt != null) {
                                cleanAnchors.add(
                                    AltCorpusChapter(
                                        index = pair.first.index,
                                        altIndex = pair.second.chapter.index,
                                        title = pair.second.chapter.name,
                                        text = txt
                                    )
                                )
                            }
                        }
                        val cleanTail = ArrayList<AltCorpusChapter>()
                        for ((pair, fut) in altTailFuts) {
                            val rem = (altDeadline - System.currentTimeMillis()).coerceAtLeast(150L)
                            val txt = runCatching { fut.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()
                            if (txt != null) {
                                cleanTail.add(
                                    AltCorpusChapter(
                                        index = pair.first.index,
                                        altIndex = pair.second.chapter.index,
                                        title = pair.second.chapter.name,
                                        text = txt
                                    )
                                )
                            }
                        }
                        altAnchorFuts.forEach { if (!it.second.isDone) it.second.cancel(true) }
                        altTailFuts.forEach { if (!it.second.isDone) it.second.cancel(true) }
                        if (cleanAnchors.size >= 2 && cleanTail.size >= 3) {
                            altSourceName = altSrc.sourceName
                            altSourceUrl = altSrc.sourceUrl
                            altChapters = (cleanAnchors + cleanTail).sortedBy { it.index }
                            break
                        }
                    }
                }

                val result = WideSpanBook(
                    title = title,
                    author = match.author,
                    genre = genre,
                    isToughClassic = entry.isToughClassic,
                    source = src.sourceName,
                    sourceUrl = src.sourceUrl,
                    totalToc = toc.size,
                    storyTocSize = storyToc.size,
                    rawFront = rawFront,
                    anchors = anchors,
                    tail = tail,
                    altSourceName = altSourceName,
                    altSourceUrl = altSourceUrl,
                    altChapters = altChapters
                )
                println(
                    "[WIDESPAN_OK] $title [$genre tough=${entry.isToughClassic}] via ${src.sourceName}(${baseSourceHost(src.sourceUrl)}) " +
                        "toc=${toc.size}/${storyToc.size} front=${rawFront.size} anchors=${anchors.size} tail=${tail.size} " +
                        "alt=${altSourceName?.let { "$it(${baseSourceHost(altSourceUrl.orEmpty())}:${altChapters.size}ch)" } ?: "none"}"
                )
                return result
            }
            println("[WIDESPAN_SKIP] $title [$genre]")
            return null
        }

        val cursor = AtomicInteger(0)
        val bookPool = Executors.newFixedThreadPool(fetchWorkers)
        try {
            val workerTasks = (0 until fetchWorkers).map {
                bookPool.submit {
                    while (true) {
                        val idx = cursor.getAndIncrement()
                        if (idx >= targets.size) break
                        val entry = targets[idx]
                        val normTitle = normalizeFetchTitle(entry.title)
                        val (shouldRun, checkAlt) = synchronized(stateLock) {
                            val total = fetchedBooks.size
                            val alts = altCount.get()
                            val needMoreBooks = total < targetBooks && normTitle !in existingTitles
                            val needReplacementForAlt = total >= targetBooks && alts < 18 && normTitle !in existingTitles
                            val want = needMoreBooks || needReplacementForAlt
                            val wantAlt = alts < 22 || total < targetBooks
                            want to (wantAlt || needReplacementForAlt)
                        }
                        if (!shouldRun) continue

                        val book = tryFetchWideSpanBook(entry, checkAlt = checkAlt) ?: continue
                        var checkpointSnapshot: List<WideSpanBook>? = null
                        var committedCount = 0
                        synchronized(stateLock) {
                            if (normTitle in existingTitles) return@synchronized
                            if (fetchedBooks.size < targetBooks) {
                                fetchedBooks.add(book)
                                existingTitles.add(normTitle)
                                if (!book.altSourceName.isNullOrBlank()) altCount.incrementAndGet()
                                committedCount = newlyFetched.incrementAndGet()
                            } else if (altCount.get() < 18 && !book.altSourceName.isNullOrBlank()) {
                                val dropIdx = fetchedBooks.indexOfLast { !it.isToughClassic && it.altSourceName.isNullOrBlank() }
                                if (dropIdx >= 0) {
                                    val dropped = fetchedBooks.removeAt(dropIdx)
                                    existingTitles.remove(normalizeFetchTitle(dropped.title))
                                    fetchedBooks.add(book)
                                    existingTitles.add(normTitle)
                                    altCount.incrementAndGet()
                                    committedCount = newlyFetched.incrementAndGet()
                                }
                            }
                            if (committedCount > 0 && committedCount % 5 == 0) {
                                checkpointSnapshot = fetchedBooks.toList()
                            }
                        }
                        if (checkpointSnapshot != null) {
                            synchronized(ioLock) {
                                writeTextAtomic(outFile, gson.toJson(WideSpanCorpusData(checkpointSnapshot!!)))
                                println("[WIDESPAN_CHECKPOINT] saved ${checkpointSnapshot!!.size} books (alt=${altCount.get()}) -> ${outFile.name}")
                            }
                        }
                    }
                }
            }
            bookPool.shutdown()
            workerTasks.forEach { it.get() }
        } finally {
            bookPool.shutdownNow()
            chapterPool.shutdownNow()
        }

        synchronized(ioLock) {
            writeTextAtomic(outFile, gson.toJson(WideSpanCorpusData(fetchedBooks)))
        }
        val finalAltCount = fetchedBooks.count { !it.altSourceName.isNullOrBlank() }
        val toughCount = fetchedBooks.count { it.isToughClassic }
        val genreSet = fetchedBooks.mapTo(HashSet()) { it.genre }
        println(
            "WIDESPAN_SAVED books=${fetchedBooks.size} tough=$toughCount altBooks=$finalAltCount " +
                "genres=${genreSet.size} -> ${outFile.absolutePath}"
        )
        assertTrue("need 40 wide-span books, got ${fetchedBooks.size}", fetchedBooks.size >= targetBooks)
        assertTrue("need >= 18 altSource books, got $finalAltCount", finalAltCount >= 18)
    }

    private fun evaluateCastAndBigramSignals(books: List<CorpusBook>, rng: Random): Map<String, Double> {
        val castByBook = LinkedHashMap<String, Pair<V8BookCastProfile, V8BigramProfile>>()
        val firstPersonByBook = LinkedHashMap<String, Double>()
        for (book in books) {
            val block = contiguousWindow(book)
            val refs = block.take(5)
            val cast = V8BookCastProfile.build(
                referenceTexts = refs.map { it.text },
                bookTitle = book.title,
                referenceTitles = refs.map { it.title }
            )
            val bigram = V8BigramProfile.build(refs.map { it.text })
            val narration = V8NarrationStyle.combine(refs.map { it.text })
            castByBook[book.title] = cast to bigram
            firstPersonByBook[book.title] = narration.firstPersonRatio
            println(
                String.format(
                    Locale.ROOT,
                    "BOOK_CAST title=%-14s genre=%-18s reliable=%-5s refHit=%.2f 1stP=%.2f loo=%.3f protags=%s supp=%s",
                    book.title,
                    book.genre,
                    cast.reliable,
                    cast.referenceHitRatio,
                    narration.firstPersonRatio,
                    bigram.looMedian,
                    cast.protagonists.joinToString(",") { it.name },
                    cast.supporting.take(5).joinToString(",") { it.name }
                )
            )
        }

        val castPos = ArrayList<Double>()
        val castNegSame = ArrayList<Double>()
        val castNegCross = ArrayList<Double>()
        val bgPos = ArrayList<Double>()
        val bgNegSame = ArrayList<Double>()
        val bgNegCross = ArrayList<Double>()
        val halfPos = ArrayList<Double>()
        val halfNegSame = ArrayList<Double>()
        val halfNegCross = ArrayList<Double>()

        val leakCounts = HashMap<String, Int>()
        val negSamplePerBook = if (books.size > 30) 15 else books.size

        for (book in books) {
            val (cast, bg) = castByBook.getValue(book.title)
            val block = contiguousWindow(book)
            val rest = block.drop(5)
            for (ch in rest) {
                castPos.add(cast.match(ch.text).ownScore)
                bgPos.add(bg.relativeRatio(ch.text))
                if (ch.text.length >= 1200) {
                    val mid = ch.text.length / 2
                    halfPos.add(v8BigramCosine(ch.text.substring(0, mid), ch.text.substring(mid)))
                }
            }
            val otherBooks = books.filter { it.title != book.title }
            val sameOthers = otherBooks.filter { it.genre == book.genre }.shuffled(rng).take(negSamplePerBook)
            val crossOthers = otherBooks.filter { it.genre != book.genre }.shuffled(rng).take(negSamplePerBook)
            for (other in sameOthers + crossOthers) {
                val same = other.genre == book.genre
                val targetCast = if (same) castNegSame else castNegCross
                val targetBg = if (same) bgNegSame else bgNegCross
                val targetHalf = if (same) halfNegSame else halfNegCross
                val sample = other.chapters.shuffled(rng).take(if (books.size > 30) 4 else 6)
                val bookCollidedMembers = HashSet<String>()
                for (och in sample) {
                    val m = cast.match(och.text)
                    targetCast.add(m.ownScore)
                    if (m.ownScore > 0.0) {
                        cast.members.forEach { member ->
                            if (och.text.contains(member.name)) bookCollidedMembers.add("${member.name}(${member.role})")
                        }
                    }
                    targetBg.add(bg.relativeRatio(och.text))
                    if (rest.isNotEmpty() && rest.first().text.length >= 800 && och.text.length >= 800) {
                        val prefix = rest[rng.nextInt(rest.size)].text.take(900)
                        val suffix = och.text.take(900)
                        targetHalf.add(v8BigramCosine(prefix, suffix))
                    }
                }
                bookCollidedMembers.forEach { term -> leakCounts[term] = (leakCounts[term] ?: 0) + 1 }
            }
        }
        val castNegAll = castNegSame + castNegCross
        val bgNegAll = bgNegSame + bgNegCross
        val halfNegAll = halfNegSame + halfNegCross
        println(
            String.format(
                Locale.ROOT,
                "CAST_ROC_AUC overall=%.4f vs_same_genre=%.4f vs_cross_genre=%.4f ownZeroPos=%.1f%% negZero=%.1f%%",
                computeRocAuc(castPos, castNegAll),
                if (castNegSame.isNotEmpty()) computeRocAuc(castPos, castNegSame) else Double.NaN,
                if (castNegCross.isNotEmpty()) computeRocAuc(castPos, castNegCross) else Double.NaN,
                100.0 * castPos.count { it > 0.0 } / castPos.size.coerceAtLeast(1),
                100.0 * castNegAll.count { it == 0.0 } / castNegAll.size.coerceAtLeast(1)
            )
        )
        println(
            String.format(
                Locale.ROOT,
                "BIGRAM_ROC_AUC overall=%.4f vs_same_genre=%.4f vs_cross_genre=%.4f",
                computeRocAuc(bgPos, bgNegAll),
                if (bgNegSame.isNotEmpty()) computeRocAuc(bgPos, bgNegSame) else Double.NaN,
                if (bgNegCross.isNotEmpty()) computeRocAuc(bgPos, bgNegCross) else Double.NaN
            )
        )
        println(
            String.format(
                Locale.ROOT,
                "HALF_COS_SPLICE_AUC overall=%.4f vs_same_genre=%.4f vs_cross_genre=%.4f",
                computeRocAuc(halfPos, halfNegAll),
                if (halfNegSame.isNotEmpty()) computeRocAuc(halfPos, halfNegSame) else Double.NaN,
                if (halfNegCross.isNotEmpty()) computeRocAuc(halfPos, halfNegCross) else Double.NaN
            )
        )
        val topLeaks = leakCounts.entries.sortedByDescending { it.value }.take(30)
        println("STOP_WORD_LEAK_AUDIT top=${topLeaks.size}: " + topLeaks.joinToString(", ") { "${it.key}:${it.value}" })
        return firstPersonByBook
    }

    private fun buildMidSpliceCases(books: List<CorpusBook>, rng: Random): List<EvalCase> {
        val cases = ArrayList<EvalCase>()
        val blocks = books.associateWith { contiguousWindow(it) }
        val sameGenreBooks = books.filter { b -> books.any { o -> o.title != b.title && o.genre == b.genre } }

        fun pickDonor(book: CorpusBook, sameGenre: Boolean): Pair<CorpusBook, CorpusChapter>? {
            val pool = books.filter { other ->
                other.title != book.title && (if (sameGenre) other.genre == book.genre else other.genre != book.genre)
            }
            if (pool.isEmpty()) return null
            val b = pool[rng.nextInt(pool.size)]
            val ch = b.chapters.filter { it.text.length >= 700 }.ifEmpty { b.chapters }
            return b to ch[rng.nextInt(ch.size)]
        }

        val cutoffs = listOf(0.30, 0.50, 0.65, 0.75)
        for (book in books) {
            val block = blocks.getValue(book)
            val longPos = (5 until block.size - 1).filter { block[it].text.length >= 1_000 }
            if (longPos.isEmpty()) continue
            cutoffs.forEachIndexed { idx, frac ->
                val (dBook, donor) = pickDonor(book, sameGenre = false) ?: return@forEachIndexed
                val pos = longPos[idx % longPos.size]
                val prev = block.subList(0, pos).map { V8ChapterContext(it.index, it.title, it.text) }
                val cut = (block[pos].text.length * frac).toInt().coerceAtLeast(220)
                val splicedText = block[pos].text.take(cut) + "\n" + donor.text.take(1_200)
                val curr = V8ChapterContext(block[pos].index, block[pos].title, splicedText)
                val next = listOf(V8ChapterContext(block[pos + 1].index, block[pos + 1].title, block[pos + 1].text))
                cases.add(EvalCase("WRONG_MID_SPLICED_CROSS_GENRE", true, prev, curr, next, book.title, book.genre, dBook.title, frac))
            }
            // Embedded chapter heading splice
            val (hdBook, hDonor) = pickDonor(book, sameGenre = false) ?: continue
            val hPos = longPos.first()
            val hPrev = block.subList(0, hPos).map { V8ChapterContext(it.index, it.title, it.text) }
            val hCut = (block[hPos].text.length * 0.50).toInt().coerceAtLeast(240)
            val hText = block[hPos].text.take(hCut) + "\n第328章 异界风暴突袭\n" + hDonor.text.take(1_100)
            cases.add(
                EvalCase(
                    "WRONG_EMBEDDED_HEADING_SPLICE",
                    true,
                    hPrev,
                    V8ChapterContext(block[hPos].index, block[hPos].title, hText),
                    listOf(V8ChapterContext(block[hPos + 1].index, block[hPos + 1].title, block[hPos + 1].text)),
                    book.title,
                    book.genre,
                    hdBook.title,
                    0.50
                )
            )
        }
        for (book in sameGenreBooks) {
            val block = blocks.getValue(book)
            val longPos = (5 until block.size - 1).filter { block[it].text.length >= 1_000 }
            if (longPos.isEmpty()) continue
            cutoffs.forEachIndexed { idx, frac ->
                val (dBook, donor) = pickDonor(book, sameGenre = true) ?: return@forEachIndexed
                val pos = longPos[idx % longPos.size]
                val prev = block.subList(0, pos).map { V8ChapterContext(it.index, it.title, it.text) }
                val cut = (block[pos].text.length * frac).toInt().coerceAtLeast(220)
                val splicedText = block[pos].text.take(cut) + "\n" + donor.text.take(1_200)
                val curr = V8ChapterContext(block[pos].index, block[pos].title, splicedText)
                val next = listOf(V8ChapterContext(block[pos + 1].index, block[pos + 1].title, block[pos + 1].text))
                cases.add(EvalCase("WRONG_MID_SPLICED_SAME_GENRE", true, prev, curr, next, book.title, book.genre, dBook.title, frac))
            }
        }
        return cases
    }

    private fun printMidSpliceReport(
        midOutcomes: List<Pair<EvalCase, V8PsbmtResult>>,
        combinedOutcomes: List<Pair<EvalCase, V8PsbmtResult>>,
        elapsedMs: Long,
        stats: V8SemanticCacheStats
    ) {
        println("MID_SPLICE_EVAL n=${midOutcomes.size} elapsedMs=$elapsedMs onnxRuns=${stats.onnxRuns} memHits=${stats.memoryHits}")
        val byCat = midOutcomes.groupBy { it.first.category }
        for ((cat, list) in byCat) {
            val wrong = list.count { it.second.status == V8PsbmtStatus.WRONG_CONFIRMED }
            val susp = list.count { it.second.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED }
            val norm = list.count { it.second.status == V8PsbmtStatus.NORMAL }
            println(String.format(Locale.ROOT, "  %-30s total=%3d WRONG=%3d SUSPECT=%3d NORMAL=%3d R=%.4f", cat, list.size, wrong, susp, norm, wrong.toDouble() / list.size.coerceAtLeast(1)))
        }
        val byCut = midOutcomes.groupBy { it.first.cutoffFraction }.toSortedMap(compareBy<Double?> { it ?: -1.0 })
        for ((cut, list) in byCut) {
            val wrong = list.count { it.second.status == V8PsbmtStatus.WRONG_CONFIRMED }
            println(String.format(Locale.ROOT, "  MID_SPLICE_CUTOFF frac=%.2f total=%3d WRONG=%3d recall=%.4f", cut ?: 0.0, list.size, wrong, wrong.toDouble() / list.size.coerceAtLeast(1)))
        }
        val midCore = midOutcomes.filter { (c, _) -> (c.cutoffFraction ?: 0.0) in 0.25..0.66 }
        val midCoreRecall = midCore.count { (_, r) -> r.status == V8PsbmtStatus.WRONG_CONFIRMED }.toDouble() / midCore.size.coerceAtLeast(1)
        println(String.format(Locale.ROOT, "  MID_SPLICE_CORE(30%%/50%%/65%%)    total=%3d WRONG=%3d recall=%.4f", midCore.size, midCore.count { it.second.status == V8PsbmtStatus.WRONG_CONFIRMED }, midCoreRecall))
        printMetrics("COMBINED_ALL_STRICT(WRONG_CONF)", combinedOutcomes, isPredPos = { it.status == V8PsbmtStatus.WRONG_CONFIRMED })
        printMetrics("COMBINED_ALL_SOFT(W|S)", combinedOutcomes, isPredPos = { it.status == V8PsbmtStatus.WRONG_CONFIRMED || it.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED })
    }

    private fun printGenreAndErrorAnalysis(
        origOutcomes: List<Pair<EvalCase, V8PsbmtResult>>,
        combinedOutcomes: List<Pair<EvalCase, V8PsbmtResult>>,
        firstPersonByBook: Map<String, Double> = emptyMap()
    ) {
        println("GENRE_BREAKDOWN_ORIG (original 6 categories):")
        printGenreTable(origOutcomes)
        println("GENRE_BREAKDOWN_ALL (original + mid-splice):")
        printGenreTable(combinedOutcomes)

        if (firstPersonByBook.isNotEmpty()) {
            fun printPersonBucketTable(label: String, list: List<Pair<EvalCase, V8PsbmtResult>>) {
                println(label)
                val grouped = list.groupBy { (c, _) ->
                    if ((firstPersonByBook[c.bookTitle] ?: 0.0) >= 0.35) "1st_PERSON(1stP>=0.35)" else "3rd_PERSON(1stP<0.35)"
                }.toSortedMap()
                for ((bucket, items) in grouped) {
                    var tp = 0; var fp = 0; var fn = 0; var tn = 0
                    for ((c, r) in items) {
                        val pred = r.status == V8PsbmtStatus.WRONG_CONFIRMED
                        if (c.expectedWrong && pred) tp++
                        else if (!c.expectedWrong && pred) fp++
                        else if (c.expectedWrong && !pred) fn++
                        else tn++
                    }
                    val prec = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
                    val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
                    val f1 = if (prec + rec > 0) 2 * prec * rec / (prec + rec) else 0.0
                    val fpr = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
                    val bookCount = items.map { it.first.bookTitle }.toSet().size
                    println(String.format(Locale.ROOT, "  NARRATION=%-24s books=%3d n=%4d TP=%4d FP=%3d FN=%3d TN=%4d P=%.4f R=%.4f F1=%.4f FPR=%.4f", bucket, bookCount, items.size, tp, fp, fn, tn, prec, rec, f1, fpr))
                }
            }
            printPersonBucketTable("NARRATION_BREAKDOWN_ORIG (1stP>=0.35 vs <0.35):", origOutcomes)
            printPersonBucketTable("NARRATION_BREAKDOWN_ALL (1stP>=0.35 vs <0.35):", combinedOutcomes)

            val byBookAll = combinedOutcomes.groupBy { it.first.bookTitle }
            val worstFpBooks = byBookAll.entries.mapNotNull { (title, items) ->
                val negs = items.filter { !it.first.expectedWrong }
                val fpCount = negs.count { it.second.status == V8PsbmtStatus.WRONG_CONFIRMED }
                if (fpCount == 0) null
                else Triple(title, items.first().first.genre, fpCount to negs.size)
            }.sortedWith(
                compareByDescending<Triple<String, String, Pair<Int, Int>>> { it.third.first }
                    .thenByDescending { it.third.first.toDouble() / it.third.second.coerceAtLeast(1) }
                    .thenBy { it.first }
            ).take(15)
            println("TOP_15_WORST_FP_BOOKS (combined):")
            worstFpBooks.forEach { (title, genre, counts) ->
                val (fpCount, negTotal) = counts
                val fpr = fpCount.toDouble() / negTotal.coerceAtLeast(1)
                val ratio1stP = firstPersonByBook[title] ?: 0.0
                println(String.format(Locale.ROOT, "  WORST_FP title=%-18s genre=%-18s 1stP=%.2f FP=%2d/%2d FPR=%.4f", title, genre, ratio1stP, fpCount, negTotal, fpr))
            }

            val byBookOrig = origOutcomes.groupBy { it.first.bookTitle }
            val worstFnBooks = byBookOrig.entries.mapNotNull { (title, items) ->
                val poss = items.filter { it.first.expectedWrong }
                val fnCount = poss.count { it.second.status != V8PsbmtStatus.WRONG_CONFIRMED }
                if (fnCount == 0) null
                else Triple(title, items.first().first.genre, fnCount to poss.size)
            }.sortedWith(
                compareByDescending<Triple<String, String, Pair<Int, Int>>> { it.third.first }
                    .thenByDescending { it.third.first.toDouble() / it.third.second.coerceAtLeast(1) }
                    .thenBy { it.first }
            ).take(15)
            println("TOP_15_WORST_FN_ORIG_BOOKS (original 6-cat):")
            worstFnBooks.forEach { (title, genre, counts) ->
                val (fnCount, posTotal) = counts
                val recall = 1.0 - fnCount.toDouble() / posTotal.coerceAtLeast(1)
                val ratio1stP = firstPersonByBook[title] ?: 0.0
                println(String.format(Locale.ROOT, "  WORST_FN title=%-18s genre=%-18s 1stP=%.2f FN=%2d/%2d R=%.4f", title, genre, ratio1stP, fnCount, posTotal, recall))
            }
        }

        val fps = combinedOutcomes.filter { (c, r) -> !c.expectedWrong && r.status == V8PsbmtStatus.WRONG_CONFIRMED }
        val fnsOrig = origOutcomes.filter { (c, r) -> c.expectedWrong && r.status != V8PsbmtStatus.WRONG_CONFIRMED }
        println("ERROR_ANALYSIS_FP count=${fps.size} (all false positives):")
        fps.take(40).forEach { (c, r) ->
            println(
                String.format(
                    Locale.ROOT,
                    "  FP [%s] %s (%s) ch=%d(%s) status=%s type=%s off=%s own=%.2f fLead=%s(%.2f) bgCos=%.3f bgRat=%.2f semMed=%.3f lowRat=%.2f flip=%s",
                    c.genre, c.bookTitle, c.category, c.current.index, c.current.title.take(12),
                    r.status, r.type, r.offset?.toString() ?: "null",
                    (r.evidence["wholeCastOwnScore"] as? Number)?.toDouble() ?: -1.0,
                    r.evidence["wholeCastForeignLeadName"]?.toString() ?: "-",
                    (r.evidence["wholeCastForeignLeadScore"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeBigramCos"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeBigramRatio"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeSemanticMedian"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeLowRatio"] as? Number)?.toDouble() ?: -1.0,
                    r.evidence["wholeNarrationPersonFlip"]?.toString() ?: "-"
                )
            )
        }
        println("ERROR_ANALYSIS_FN_ORIG count=${fnsOrig.size} (first 35 missed wrong chapters in orig 6-cat):")
        fnsOrig.take(35).forEach { (c, r) ->
            println(
                String.format(
                    Locale.ROOT,
                    "  FN [%s] %s (%s) ch=%d status=%s type=%s own=%.2f fLead=%s(%.2f) bgCos=%.3f bgRat=%.2f semMed=%.3f lowRat=%.2f fResc=%s",
                    c.genre, c.bookTitle, c.category, c.current.index,
                    r.status, r.type,
                    (r.evidence["wholeCastOwnScore"] as? Number)?.toDouble() ?: -1.0,
                    r.evidence["wholeCastForeignLeadName"]?.toString() ?: "-",
                    (r.evidence["wholeCastForeignLeadScore"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeBigramCos"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeBigramRatio"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeSemanticMedian"] as? Number)?.toDouble() ?: -1.0,
                    (r.evidence["wholeLowRatio"] as? Number)?.toDouble() ?: -1.0,
                    r.evidence["wholeFutureRescue"]?.toString() ?: "-"
                )
            )
        }
    }

    private fun printRawVsStoryQualityReport(
        combinedOutcomes: List<Pair<EvalCase, V8PsbmtResult>>,
        qualityGate: V8ChapterQualityGate,
        firstPersonByBook: Map<String, Double>
    ) {
        val qualityByCase = combinedOutcomes.associate { (c, _) ->
            c to qualityGate.inspect(V8ChapterInput(c.current.index, c.current.title, c.current.text))
        }
        val excluded = combinedOutcomes.filter { (c, _) -> !qualityByCase.getValue(c).usableForStory }
        val storyOutcomes = combinedOutcomes.filter { (c, _) -> qualityByCase.getValue(c).usableForStory }

        println("=== RAW_VS_STORY_QUALITY_REPORT ===")
        println("QUALITY_GATE_EXCLUSIONS total=${excluded.size}/${combinedOutcomes.size}")
        excluded.forEach { (c, r) ->
            val q = qualityByCase.getValue(c)
            println(
                String.format(
                    Locale.ROOT,
                    "  QG_EXCLUDED [%s] book=%s cat=%s expWrong=%s ch=%d(%s) qgType=%s detStatus=%s reasons=%s",
                    c.genre, c.bookTitle, c.category, c.expectedWrong, c.current.index,
                    c.current.title.take(20), q.type, r.status, q.reasons.joinToString(";")
                )
            )
        }

        fun printSuiteStats(suiteLabel: String, items: List<Pair<EvalCase, V8PsbmtResult>>) {
            var tp = 0; var fp = 0; var fn = 0; var tn = 0
            var cleanTotal = 0; var cleanFp = 0; var cleanSusp = 0
            var wholeTotal = 0; var wholeTp = 0; var wholeFn = 0
            var spliceTotal = 0; var spliceTp = 0; var spliceFn = 0
            for ((c, r) in items) {
                val pred = r.status == V8PsbmtStatus.WRONG_CONFIRMED
                if (!c.expectedWrong) {
                    cleanTotal += 1
                    if (pred) cleanFp += 1
                    if (r.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED) cleanSusp += 1
                } else if (c.category.startsWith("WRONG_WHOLE_")) {
                    wholeTotal += 1
                    if (pred) wholeTp += 1 else wholeFn += 1
                } else if (c.category.contains("SPLICE")) {
                    spliceTotal += 1
                    if (pred) spliceTp += 1 else spliceFn += 1
                }
                if (c.expectedWrong && pred) tp++
                else if (!c.expectedWrong && pred) fp++
                else if (c.expectedWrong && !pred) fn++
                else tn++
            }
            val prec = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
            val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
            val f1 = if (prec + rec > 0) 2 * prec * rec / (prec + rec) else 0.0
            val fpr = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
            val wholeR = if (wholeTotal > 0) wholeTp.toDouble() / wholeTotal else 1.0
            val spliceR = if (spliceTotal > 0) spliceTp.toDouble() / spliceTotal else 1.0
            val lats = items.map { it.second.ms }.sorted()
            val p50 = if (lats.isNotEmpty()) lats[((lats.size - 1) * 0.50).toInt()] else 0L
            val p95 = if (lats.isNotEmpty()) lats[((lats.size - 1) * 0.95).toInt()] else 0L
            val maxMs = lats.lastOrNull() ?: 0L
            println(
                String.format(
                    Locale.ROOT,
                    "%s n=%d clean=%d cleanFP=%d cleanSusp=%d wholeTP=%d/%d(FN=%d,R=%.4f) spliceTP=%d/%d(FN=%d,R=%.4f) TP=%d FP=%d FN=%d TN=%d P=%.4f R=%.4f F1=%.4f FPR=%.4f latencyMs(p50/p95/max)=%d/%d/%d",
                    suiteLabel, items.size, cleanTotal, cleanFp, cleanSusp,
                    wholeTp, wholeTotal, wholeFn, wholeR,
                    spliceTp, spliceTotal, spliceFn, spliceR,
                    tp, fp, fn, tn, prec, rec, f1, fpr, p50, p95, maxMs
                )
            )
            if (firstPersonByBook.isNotEmpty()) {
                val grouped = items.groupBy { (c, _) ->
                    if ((firstPersonByBook[c.bookTitle] ?: 0.0) >= 0.35) "1stP>=0.35" else "3rdP<0.35"
                }.toSortedMap()
                for ((bucket, sub) in grouped) {
                    var btp = 0; var bfp = 0; var bfn = 0; var btn = 0
                    for ((c, r) in sub) {
                        val pred = r.status == V8PsbmtStatus.WRONG_CONFIRMED
                        if (c.expectedWrong && pred) btp++
                        else if (!c.expectedWrong && pred) bfp++
                        else if (c.expectedWrong && !pred) bfn++
                        else btn++
                    }
                    val bp = if (btp + bfp > 0) btp.toDouble() / (btp + bfp) else 1.0
                    val br = if (btp + bfn > 0) btp.toDouble() / (btp + bfn) else 1.0
                    val bf1 = if (bp + br > 0) 2 * bp * br / (bp + br) else 0.0
                    val bfpr = if (bfp + btn > 0) bfp.toDouble() / (bfp + btn) else 0.0
                    println(String.format(Locale.ROOT, "  %s_NARRATION %-10s books=%3d n=%4d TP=%4d FP=%3d FN=%3d TN=%4d P=%.4f R=%.4f F1=%.4f FPR=%.4f", suiteLabel, bucket, sub.map { it.first.bookTitle }.toSet().size, sub.size, btp, bfp, bfn, btn, bp, br, bf1, bfpr))
                }
            }
        }

        printSuiteStats("RAW_SUMMARY", combinedOutcomes)
        printSuiteStats("STORY_ONLY_SUMMARY", storyOutcomes)
        println("GENRE_BREAKDOWN_STORY_ONLY (usableForStory):")
        printGenreTable(storyOutcomes)

        fun formatDetailLine(prefix: String, c: EvalCase, r: V8PsbmtResult): String {
            val q = qualityByCase.getValue(c)
            val scoreVal = (r.evidence["wholeScore"] as? Number)?.toDouble()
                ?: (r.evidence["score"] as? Number)?.toDouble()
                ?: r.confidence
            val fusionProb = (r.evidence["wholeFusionProb"] as? Number)?.toDouble() ?: -1.0
            val ownCast = (r.evidence["wholeCastOwnScore"] as? Number)?.toDouble() ?: -1.0
            val flName = r.evidence["wholeCastForeignLeadName"]?.toString() ?: "-"
            val flScore = (r.evidence["wholeCastForeignLeadScore"] as? Number)?.toDouble() ?: -1.0
            val salRatio = (r.evidence["wholeSalientRatio"] as? Number)?.toDouble() ?: -1.0
            val worldOwn = (r.evidence["wholeWorldOwn"] as? Number)?.toDouble() ?: -1.0
            val bgeMed = (r.evidence["wholeSemanticMedian"] as? Number)?.toDouble() ?: -1.0
            val midOff = r.evidence["midSpliceOffset"]?.toString() ?: r.offset?.toString() ?: "-"
            val midProb = (r.evidence["midFusionProb"] as? Number)?.toDouble() ?: -1.0
            val midPreRat = (r.evidence["midSplicePrefixRatio"] as? Number)?.toDouble() ?: -1.0
            val midSufRat = (r.evidence["midSpliceSuffixRatio"] as? Number)?.toDouble() ?: -1.0
            val midProt = r.evidence["midTailProtectReason"]?.toString() ?: "-"
            return String.format(
                Locale.ROOT,
                "  %s book=%s ch=%d(%s) reason=%s/%s/qg=%s/story=%s score=%.3f fusionProb=%.3f ownCast=%.2f foreignLead=%s(%.2f) salientRatio=%.3f worldOwn=%.2f bgeMed=%.3f midSplice(off=%s,prob=%.3f,pre=%.2f,suf=%.2f,prot=%s)",
                prefix, c.bookTitle, c.current.index, c.current.title.take(18),
                c.category, r.type, q.type, q.usableForStory,
                scoreVal, fusionProb, ownCast, flName, flScore, salRatio, worldOwn, bgeMed,
                midOff, midProb, midPreRat, midSufRat, midProt
            )
        }

        val sampleFps = combinedOutcomes
            .filter { (c, r) -> !c.expectedWrong && r.status == V8PsbmtStatus.WRONG_CONFIRMED }
            .sortedByDescending { (c, _) -> qualityByCase.getValue(c).usableForStory }
            .take(20)
        println("DEV_SAMPLE_FP_20 count=${sampleFps.size}:")
        sampleFps.forEach { (c, r) -> println(formatDetailLine("SAMPLE_FP", c, r)) }

        val wholeFns = combinedOutcomes
            .filter { (c, r) -> c.expectedWrong && c.category.startsWith("WRONG_WHOLE_") && r.status != V8PsbmtStatus.WRONG_CONFIRMED }
            .take(10)
        val spliceFns = combinedOutcomes
            .filter { (c, r) -> c.expectedWrong && c.category.contains("SPLICE") && r.status != V8PsbmtStatus.WRONG_CONFIRMED }
            .take(10)
        val sampleFns = (wholeFns + spliceFns).ifEmpty {
            combinedOutcomes.filter { (c, r) -> c.expectedWrong && r.status != V8PsbmtStatus.WRONG_CONFIRMED }.take(20)
        }
        println("DEV_SAMPLE_FN_20 count=${sampleFns.size} (wholeSample=${wholeFns.size}, spliceSample=${spliceFns.size}):")
        sampleFns.forEach { (c, r) -> println(formatDetailLine("SAMPLE_FN", c, r)) }
    }

    private fun printGenreTable(outcomes: List<Pair<EvalCase, V8PsbmtResult>>) {
        val byGenre = outcomes.groupBy { it.first.genre }.toSortedMap()
        for ((genre, list) in byGenre) {
            var tp = 0; var fp = 0; var fn = 0; var tn = 0
            for ((c, r) in list) {
                val pred = r.status == V8PsbmtStatus.WRONG_CONFIRMED
                if (c.expectedWrong && pred) tp++
                else if (!c.expectedWrong && pred) fp++
                else if (c.expectedWrong && !pred) fn++
                else tn++
            }
            val prec = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
            val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
            val f1 = if (prec + rec > 0) 2 * prec * rec / (prec + rec) else 0.0
            val fpr = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
            val bookCount = list.map { it.first.bookTitle }.toSet().size
            println(String.format(Locale.ROOT, "  GENRE=%-18s books=%2d n=%3d TP=%3d FP=%2d FN=%2d TN=%3d P=%.4f R=%.4f F1=%.4f FPR=%.4f", genre, bookCount, list.size, tp, fp, fn, tn, prec, rec, f1, fpr))
        }
    }

    private fun selectSequenceBooks(books: List<CorpusBook>, blocks: Map<CorpusBook, List<CorpusChapter>>): List<CorpusBook> {
        val cleanBooks = books.filter { blocks.getValue(it).size >= 15 }
        return if (books.size >= 50) {
            cleanBooks.groupBy { it.genre }.toSortedMap().values.flatMap { it.take(3) }
        } else {
            cleanBooks.take(6)
        }
    }

    private fun buildExtendedSequenceCases(books: List<CorpusBook>, rng: Random): List<SeqCase> {
        val out = ArrayList<SeqCase>()
        val blocks = books.associateWith { contiguousWindow(it) }
        val cleanBooks = books.filter { blocks.getValue(it).size >= 15 }
        for (book in selectSequenceBooks(books, blocks)) {
            val chs = blocks.getValue(book).take(15)
            val sameDonor = cleanBooks.firstOrNull { it.title != book.title && it.genre == book.genre }
            val crossDonor = cleanBooks.first { it.title != book.title && it.genre != book.genre }
            val donor = if (out.size % 2 == 1 && sameDonor != null) sameDonor else crossDonor
            val donorTail = blocks.getValue(donor).take(5)

            // 1. SEQ_SPLICED_TAIL_CLUSTER: 11 clean (5..10 guard) + 4 spliced tail chapters (11..14)
            val splicedTailChapters = chs.take(11).mapIndexed { idx, c -> V8ChapterInput(idx, c.title, c.text) } +
                (0 until 4).map { j ->
                    val frac = listOf(0.35, 0.50, 0.65, 0.45)[j]
                    val cut = (chs[11 + j].text.length * frac).toInt().coerceAtLeast(240)
                    V8ChapterInput(11 + j, chs[11 + j].title, chs[11 + j].text.take(cut) + "\n" + donorTail[j].text.take(1_100))
                }
            out.add(
                SeqCase(
                    category = "SEQ_SPLICED_TAIL_CLUSTER",
                    expectedWrongIndices = setOf(11, 12, 13, 14),
                    expectedBoundaryOrdinal = 12,
                    request = V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "spliced-tail-${book.title}",
                        chapters = splicedTailChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
            )

            // 2. SEQ_SPLICED_TAIL_WITH_HOLE: 5..10 clean, 11=wrong, 12=wrong, 13=spliced-late, 14=wrong
            val holeTailChapters = chs.take(11).mapIndexed { idx, c -> V8ChapterInput(idx, c.title, c.text) } +
                listOf(
                    V8ChapterInput(11, chs[11].title, donorTail[0].text),
                    V8ChapterInput(12, chs[12].title, chs[12].text.take((chs[12].text.length * 0.50).toInt().coerceAtLeast(240)) + "\n" + donorTail[1].text.take(1_100)),
                    V8ChapterInput(13, chs[13].title, donorTail[2].text),
                    V8ChapterInput(14, chs[14].title, donorTail[3].text)
                )
            out.add(
                SeqCase(
                    category = "SEQ_SPLICED_TAIL_WITH_HOLE",
                    expectedWrongIndices = setOf(11, 12, 13, 14),
                    expectedBoundaryOrdinal = 12,
                    request = V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "hole-tail-${book.title}",
                        chapters = holeTailChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
            )

            // 3. SEQ_DUPLICATE_SUFFIX_TAIL: 13=clean prefix + ch 3's 650-char suffix, 14=ch 2's full duplicate
            if (chs[3].text.length >= 900 && chs[13].text.length >= 900 && chs[2].text.length >= 700) {
                val dupSuffixChapters = chs.take(13).mapIndexed { idx, c -> V8ChapterInput(idx, c.title, c.text) } +
                    listOf(
                        V8ChapterInput(13, chs[13].title, chs[13].text.take(500) + chs[3].text.takeLast(650)),
                        V8ChapterInput(14, chs[14].title, chs[2].text)
                    )
                out.add(
                    SeqCase(
                        category = "SEQ_DUPLICATE_SUFFIX_TAIL",
                        expectedWrongIndices = setOf(13, 14),
                        expectedBoundaryOrdinal = 14,
                        request = V8SourceRunRequest(
                            title = book.title,
                            author = book.author,
                            sourceKey = "dupsuf-tail-${book.title}",
                            chapters = dupSuffixChapters,
                            markableChapterIndexes = (5 until 15).toSet(),
                            contextChapterIndexes = (0 until 5).toSet()
                        )
                    )
                )
            }
        }
        return out
    }

    private fun evaluateDeepTailSearch(
        validator: V8SourceChapterValidator,
        books: List<CorpusBook>,
        rng: Random
    ) {
        println("=== DEEP_TAIL_SEARCH_EVAL ===")
        val planner = V8ValidationPlanner()
        val blocks = books.associateWith { contiguousWindow(it) }
        val cleanBooks = books.filter { blocks.getValue(it).size >= 15 }
        if (cleanBooks.size < 2) return

        val selectedTargets = if (books.size >= 50) {
            val chosen = ArrayList<CorpusBook>()
            val usedGenres = HashSet<String>()
            fun pickFromGenre(genre: String, preferFirstPerson: Boolean = false) {
                val pool = cleanBooks.filter { it.genre == genre }
                if (pool.isEmpty()) return
                val picked = if (preferFirstPerson) {
                    pool.firstOrNull { b ->
                        V8NarrationStyle.combine(blocks.getValue(b).take(5).map { it.text }).firstPersonRatio >= 0.40
                    } ?: pool.first()
                } else {
                    pool.first()
                }
                chosen.add(picked)
                usedGenres.add(genre)
            }
            pickFromGenre("xianxia")
            if (cleanBooks.any { it.genre == "urban" }) pickFromGenre("urban") else pickFromGenre("modern_romance")
            pickFromGenre("historical")
            pickFromGenre("mystery_horror", preferFirstPerson = true)
            for (b in cleanBooks) {
                if (chosen.size >= 4) break
                if (b.genre !in usedGenres) {
                    chosen.add(b)
                    usedGenres.add(b.genre)
                }
            }
            chosen
        } else {
            listOf(cleanBooks.first())
        }

        for (cleanBook in selectedTargets) {
            val donorBook = cleanBooks.firstOrNull { it.title != cleanBook.title && it.genre != cleanBook.genre }
                ?: cleanBooks.firstOrNull { it.title != cleanBook.title }
                ?: continue
            val cleanPool = blocks.getValue(cleanBook)
            val donorPool = blocks.getValue(donorBook)
            val ratio1stP = V8NarrationStyle.combine(cleanPool.take(5).map { it.text }).firstPersonRatio
            println(String.format(Locale.ROOT, "DEEP_TAIL_BOOK title=%s genre=%s 1stP=%.2f donor=%s(%s)", cleanBook.title, cleanBook.genre, ratio1stP, donorBook.title, donorBook.genre))

            for (totalChapters in listOf(1_000, 2_871)) {
                for ((badLen, withHint) in listOf(0 to false, 4 to false, 16 to false, 50 to false, 200 to false, 400 to false, 400 to true)) {
                    val boundary = if (badLen == 0) null else totalChapters - badLen
                    val allInputs = (0 until totalChapters).map { idx ->
                        val isWrong = boundary != null && idx >= boundary
                        val src = if (!isWrong) cleanPool[idx % cleanPool.size] else donorPool[(idx - (boundary ?: 0)) % donorPool.size]
                        val title = if (withHint && boundary != null && idx >= boundary) {
                            "第${idx - boundary + 1}章 错章新篇"
                        } else {
                            "第${idx + 1}章 正文"
                        }
                        // Keep core story body cached for BGE while giving each chapter a unique >500-char narrative tail so exact-duplicate MD5 does not fire on tiled benchmarks.
                        val leadName = if (!isWrong) cleanBook.title.take(1) else donorBook.title.take(1)
                        val uniqueTail = deepTailUniqueSuffix(idx, leadName)
                        V8ChapterInput(idx, title, "${src.text}\n$uniqueTail")
                    }
                    val valChapters = allInputs.map { V8ValidationChapter(it.index, it.title) }
                    val plan = planner.selectChapters(valChapters) { pos, _ -> allInputs[pos].content }
                    val hints = planner.findCatalogTitleAnomalyPositions(valChapters)
                    val session = V8TailBoundarySearchSession(
                        chapters = valChapters,
                        titleAnomalyHintPositions = hints,
                        batchSize = 16,
                        maxProbedChapters = 64
                    )
                    val inputByIndex = allInputs.associateBy { it.index }
                    fun runSubset(targets: Set<Int>): V8SourceRunResult {
                        val analysis = LinkedHashSet<Int>(plan.contextIndexes)
                        targets.forEach { t ->
                            analysis.add(t)
                            if (t + 1 < totalChapters) analysis.add(t + 1)
                        }
                        return validator.validate(
                            V8SourceRunRequest(
                                title = cleanBook.title,
                                author = cleanBook.author,
                                sourceKey = "deep-${cleanBook.title}-$totalChapters-$badLen-$withHint",
                                chapters = analysis.sorted().mapNotNull { inputByIndex[it] },
                                markableChapterIndexes = targets,
                                contextChapterIndexes = plan.contextIndexes
                            )
                        )
                    }

                    while (true) {
                        val step = session.nextBatch() ?: break
                        val res = runSubset(step.targetIndexes)
                        session.acceptBatch(step.targetIndexes, res.planningMarks)
                    }
                    val stabilized = if (!session.earlyStoppedClean && session.hasAnyBadOrSuspectMark && session.probedTargetIndexes.size > 1) {
                        runSubset(session.probedTargetIndexes).marks
                    } else {
                        V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
                    }
                    val foundBoundary = V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized)
                    val finalMarks = V8TailBoundarySelector.extrapolateBadTailSuffix(valChapters, stabilized, foundBoundary)
                    val finalByIdx = finalMarks.associateBy { it.chapterIndex }

                    var tp = 0; var fp = 0; var fn = 0
                    for (idx in 0 until totalChapters) {
                        val expWrong = boundary != null && idx >= boundary
                        val predWrong = finalByIdx[idx]?.state == V8ChapterMarkState.WRONG
                        if (expWrong && predWrong) tp++
                        else if (!expWrong && predWrong) fp++
                        else if (expWrong && !predWrong) fn++
                    }
                    val prec = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 1.0
                    val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 1.0
                    val fullF1 = if (tp == 0 && fp == 0 && fn == 0) 1.0 else if (prec + rec > 0) 2 * prec * rec / (prec + rec) else 0.0
                    val boundaryErr = when {
                        boundary == null && foundBoundary == null -> 0
                        boundary == null || foundBoundary == null -> 999
                        else -> kotlin.math.abs(foundBoundary - boundary)
                    }
                    val probed = session.probedTargetIndexes.size
                    val savedPct = 100.0 * (totalChapters - probed) / totalChapters.toDouble()
                    println(
                        String.format(
                            Locale.ROOT,
                            "  DEEP_TAIL N=%4d bad=%3d hint=%-5s probed=%2d saved=%.2f%% earlyClean=%-5s expB=%4d gotB=%4d bErr=%3d tp=%3d fp=%d fn=%d fullF1=%.4f",
                            totalChapters,
                            badLen,
                            withHint,
                            probed,
                            savedPct,
                            session.earlyStoppedClean,
                            boundary ?: -1,
                            foundBoundary ?: -1,
                            boundaryErr,
                            tp,
                            fp,
                            fn,
                            fullF1
                        )
                    )
                }
            }
        }
    }

    private fun evaluatePairwiseCosines(model: PooledCachedBgeSemanticModel, books: List<CorpusBook>, rng: Random) {
        val embedCache = HashMap<Pair<String, Int>, V8SparseVector>()
        fun vec(book: CorpusBook, ch: CorpusChapter): V8SparseVector {
            return embedCache.getOrPut(book.title to ch.index) {
                model.embed(ch.text.take(360))
            }
        }

        val consecutivePairs = ArrayList<Double>()
        val farSameBookPairs = ArrayList<Double>()
        val sameGenreOtherPairs = ArrayList<Double>()
        val crossGenreOtherPairs = ArrayList<Double>()

        for (book in books) {
            val chs = book.chapters
            for (i in 0 until chs.lastIndex) {
                if (chs[i + 1].index - chs[i].index <= 2) {
                    consecutivePairs.add(v8Cosine(vec(book, chs[i]), vec(book, chs[i + 1])))
                }
            }
            for (i in 0 until minOf(6, chs.size)) {
                for (j in chs.indices) {
                    if (chs[j].index - chs[i].index >= 8) {
                        farSameBookPairs.add(v8Cosine(vec(book, chs[i]), vec(book, chs[j])))
                    }
                }
            }
        }
        val maxOtherBooks = if (books.size > 30) 12 else books.size
        val samplePerBook = if (books.size > 30) 4 else 6
        for (i in books.indices) {
            val b1 = books[i]
            val candidates = (i + 1 until books.size).map { books[it] }
            val picked = if (candidates.size > maxOtherBooks) candidates.shuffled(rng).take(maxOtherBooks) else candidates
            for (b2 in picked) {
                val target = if (b1.genre == b2.genre) sameGenreOtherPairs else crossGenreOtherPairs
                val sample1 = b1.chapters.shuffled(rng).take(samplePerBook)
                val sample2 = b2.chapters.shuffled(rng).take(samplePerBook)
                for (c1 in sample1) {
                    for (c2 in sample2) {
                        target.add(v8Cosine(vec(b1, c1), vec(b2, c2)))
                    }
                }
            }
        }

        val allPosSame = consecutivePairs + farSameBookPairs
        val allNegOther = sameGenreOtherPairs + crossGenreOtherPairs
        val rocAuc = computeRocAuc(allPosSame, allNegOther)
        val rocSameGenre = if (sameGenreOtherPairs.isNotEmpty()) computeRocAuc(allPosSame, sameGenreOtherPairs) else Double.NaN
        val rocCrossGenre = if (crossGenreOtherPairs.isNotEmpty()) computeRocAuc(allPosSame, crossGenreOtherPairs) else Double.NaN

        println("PAIRWISE_COSINES:")
        println("  same_consecutive  ${distSummary(consecutivePairs)}")
        println("  same_book_far     ${distSummary(farSameBookPairs)}")
        println("  other_same_genre  ${distSummary(sameGenreOtherPairs)}")
        println("  other_cross_genre ${distSummary(crossGenreOtherPairs)}")
        println(String.format(Locale.ROOT, "PAIRWISE_ROC_AUC overall=%.4f vs_same_genre=%.4f vs_cross_genre=%.4f", rocAuc, rocSameGenre, rocCrossGenre))
    }

    private fun contiguousWindow(book: CorpusBook): List<CorpusChapter> {
        val chs = book.chapters
        val run = ArrayList<CorpusChapter>()
        var best = emptyList<CorpusChapter>()
        for (c in chs) {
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

    private fun buildSingleChapterCases(books: List<CorpusBook>, rng: Random): List<EvalCase> {
        val cases = ArrayList<EvalCase>()

        val blocks = books.associateWith { contiguousWindow(it) }

        // 1. NORMAL_CONSECUTIVE (>= 40)
        for (book in books) {
            val block = blocks.getValue(book)
            for (pos in 5 until block.size - 1) {
                val prev = block.subList(0, pos).map { V8ChapterContext(it.index, it.title, it.text) }
                val curr = V8ChapterContext(block[pos].index, block[pos].title, block[pos].text)
                val next = listOf(V8ChapterContext(block[pos + 1].index, block[pos + 1].title, block[pos + 1].text))
                cases.add(EvalCase("NORMAL_CONSECUTIVE", expectedWrong = false, previous = prev, current = curr, next = next, bookTitle = book.title, genre = book.genre))
            }
        }

        // 2. NORMAL_SCENE_JUMP (>= 20)
        for (book in books) {
            val block = blocks.getValue(book)
            if (block.size < 12) continue
            val farPool = book.chapters.filter { it.index - block[4].index >= 8 }
            val sampled = (farPool.dropLast(1).ifEmpty { block.subList(9, block.size - 1) }).take(6)
            for (far in sampled) {
                val farIdx = book.chapters.indexOf(far)
                val nextCh = book.chapters.getOrNull(farIdx + 1) ?: continue
                val prev = block.take(5).map { V8ChapterContext(it.index, it.title, it.text) }
                val curr = V8ChapterContext(far.index, far.title, far.text)
                val next = listOf(V8ChapterContext(nextCh.index, nextCh.title, nextCh.text))
                cases.add(EvalCase("NORMAL_SCENE_JUMP", expectedWrong = false, previous = prev, current = curr, next = next, bookTitle = book.title, genre = book.genre))
            }
        }

        // Helper to pick donor chapter from another book
        fun donorFor(book: CorpusBook, sameGenre: Boolean, count: Int): List<CorpusChapter> {
            val pool = books.filter { other ->
                other.title != book.title && (if (sameGenre) other.genre == book.genre else other.genre != book.genre)
            }.flatMap { it.chapters }
            return pool.shuffled(rng).take(count)
        }

        // 3. WRONG_WHOLE_CROSS_GENRE (>= 25)
        for (book in books) {
            val block = blocks.getValue(book)
            val donors = donorFor(book, sameGenre = false, count = 5)
            donors.forEachIndexed { i, donor ->
                val pos = 5 + (i % (block.size - 6))
                val prev = block.subList(0, pos).map { V8ChapterContext(it.index, it.title, it.text) }
                val curr = V8ChapterContext(block[pos].index, block[pos].title, donor.text)
                val next = listOf(V8ChapterContext(block[pos + 1].index, block[pos + 1].title, block[pos + 1].text))
                cases.add(EvalCase("WRONG_WHOLE_CROSS_GENRE", expectedWrong = true, previous = prev, current = curr, next = next, bookTitle = book.title, genre = book.genre, donorBook = "cross"))
            }
        }

        // 4. WRONG_WHOLE_SAME_GENRE (>= 25)
        val sameGenreBooks = books.filter { b -> books.any { o -> o.title != b.title && o.genre == b.genre } }
        val perSameGenreBook = if (sameGenreBooks.isNotEmpty()) maxOf(6, 28 / sameGenreBooks.size) else 0
        for (book in sameGenreBooks) {
            val block = blocks.getValue(book)
            val donors = donorFor(book, sameGenre = true, count = perSameGenreBook)
            donors.forEachIndexed { i, donor ->
                val pos = 5 + (i % (block.size - 6))
                val prev = block.subList(0, pos).map { V8ChapterContext(it.index, it.title, it.text) }
                val curr = V8ChapterContext(block[pos].index, block[pos].title, donor.text)
                val next = listOf(V8ChapterContext(block[pos + 1].index, block[pos + 1].title, block[pos + 1].text))
                cases.add(EvalCase("WRONG_WHOLE_SAME_GENRE", expectedWrong = true, previous = prev, current = curr, next = next, bookTitle = book.title, genre = book.genre, donorBook = "same"))
            }
        }

        // 5. WRONG_SPLICED_CROSS_GENRE (>= 20)
        for (book in books) {
            val block = blocks.getValue(book)
            val donors = donorFor(book, sameGenre = false, count = 4)
            donors.forEachIndexed { i, donor ->
                val pos = 5 + (i % (block.size - 6))
                val prefixLen = listOf(120, 170, 220, 270)[i % 4]
                val prev = block.subList(0, pos).map { V8ChapterContext(it.index, it.title, it.text) }
                val splicedText = block[pos].text.take(prefixLen) + "\n" + donor.text.take(900)
                val curr = V8ChapterContext(block[pos].index, block[pos].title, splicedText)
                val next = listOf(V8ChapterContext(block[pos + 1].index, block[pos + 1].title, block[pos + 1].text))
                cases.add(EvalCase("WRONG_SPLICED_CROSS_GENRE", expectedWrong = true, previous = prev, current = curr, next = next, bookTitle = book.title, genre = book.genre, donorBook = "cross"))
            }
        }

        // 6. WRONG_SPLICED_SAME_GENRE (>= 20)
        val perSameGenreSpliced = if (sameGenreBooks.isNotEmpty()) maxOf(5, 22 / sameGenreBooks.size) else 0
        for (book in sameGenreBooks) {
            val block = blocks.getValue(book)
            val donors = donorFor(book, sameGenre = true, count = perSameGenreSpliced)
            donors.forEachIndexed { i, donor ->
                val pos = 5 + (i % (block.size - 6))
                val prefixLen = listOf(120, 170, 220, 270)[i % 4]
                val prev = block.subList(0, pos).map { V8ChapterContext(it.index, it.title, it.text) }
                val splicedText = block[pos].text.take(prefixLen) + "\n" + donor.text.take(900)
                val curr = V8ChapterContext(block[pos].index, block[pos].title, splicedText)
                val next = listOf(V8ChapterContext(block[pos + 1].index, block[pos + 1].title, block[pos + 1].text))
                cases.add(EvalCase("WRONG_SPLICED_SAME_GENRE", expectedWrong = true, previous = prev, current = curr, next = next, bookTitle = book.title, genre = book.genre, donorBook = "same"))
            }
        }

        return cases
    }

    private fun buildSequenceCases(books: List<CorpusBook>, rng: Random): List<SeqCase> {
        val out = ArrayList<SeqCase>()
        val blocks = books.associateWith { contiguousWindow(it) }
        val cleanBooks = books.filter { blocks.getValue(it).size >= 15 }
        for (book in selectSequenceBooks(books, blocks)) {
            val chs = blocks.getValue(book).take(15)
            // SEQ_ALL_CLEAN (6 clean guard + 4 remaining = 10 markable chapters)
            out.add(
                SeqCase(
                    category = "SEQ_ALL_CLEAN",
                    expectedWrongIndices = emptySet(),
                    expectedBoundaryOrdinal = null,
                    request = V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "clean-${book.title}",
                        chapters = chs.mapIndexed { idx, c -> V8ChapterInput(idx, c.title, c.text) },
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
            )
            // SEQ_TAIL_CLUSTER: 11 clean (5..10 clean guard = 6 marks) + 4 wrong tail chapters (11..14)
            val sameDonorBook = cleanBooks.firstOrNull { it.title != book.title && it.genre == book.genre }
            val crossDonorBook = cleanBooks.first { it.title != book.title && it.genre != book.genre }
            val donorBook = if (out.size % 2 == 1 && sameDonorBook != null) sameDonorBook else crossDonorBook
            val donorTail = blocks.getValue(donorBook).take(4)
            val tailChapters = chs.take(11).mapIndexed { idx, c -> V8ChapterInput(idx, c.title, c.text) } +
                donorTail.mapIndexed { j, d -> V8ChapterInput(11 + j, chs[11 + j].title, d.text) }
            out.add(
                SeqCase(
                    category = "SEQ_TAIL_CLUSTER",
                    expectedWrongIndices = setOf(11, 12, 13, 14),
                    expectedBoundaryOrdinal = 12,
                    request = V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "tail-${book.title}-${donorBook.title}",
                        chapters = tailChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
            )
            // SEQ_ISOLATED_WRONG: index 8 corrupted (alternating whole & spliced), followed by clean 9..14
            val isoDonor = crossDonorBook.chapters[rng.nextInt(crossDonorBook.chapters.size)]
            val isoText = if (out.count { it.category == "SEQ_ISOLATED_WRONG" } % 2 == 0) {
                isoDonor.text
            } else {
                chs[8].text.take(180) + "\n" + isoDonor.text.take(900)
            }
            val isoChapters = chs.mapIndexed { idx, c ->
                V8ChapterInput(idx, c.title, if (idx == 8) isoText else c.text)
            }
            out.add(
                SeqCase(
                    category = "SEQ_ISOLATED_WRONG",
                    expectedWrongIndices = setOf(8),
                    expectedBoundaryOrdinal = null,
                    request = V8SourceRunRequest(
                        title = book.title,
                        author = book.author,
                        sourceKey = "iso-${book.title}",
                        chapters = isoChapters,
                        markableChapterIndexes = (5 until 15).toSet(),
                        contextChapterIndexes = (0 until 5).toSet()
                    )
                )
            )
        }
        return out
    }

    private fun printSingleChapterReport(
        outcomes: List<Pair<EvalCase, V8PsbmtResult>>,
        elapsedMs: Long,
        stats: V8SemanticCacheStats
    ) {
        println("SINGLE_CHAPTER_EVAL n=${outcomes.size} elapsedMs=$elapsedMs onnxRuns=${stats.onnxRuns} memHits=${stats.memoryHits}")
        val byCat = outcomes.groupBy { it.first.category }
        for ((cat, list) in byCat) {
            val n = list.size
            val norm = list.count { it.second.status == V8PsbmtStatus.NORMAL }
            val susp = list.count { it.second.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED }
            val wrong = list.count { it.second.status == V8PsbmtStatus.WRONG_CONFIRMED }
            val other = n - norm - susp - wrong
            println(String.format(Locale.ROOT, "  %-26s total=%3d NORMAL=%3d SUSPECT=%3d WRONG=%3d OTHER=%2d", cat, n, norm, susp, wrong, other))
            val numKeys = list.flatMap { it.second.evidence.entries }
                .filter { it.value is Number }
                .map { it.key }
                .toSortedSet()
            val statsLine = numKeys.mapNotNull { k ->
                val vals = list.mapNotNull { (it.second.evidence[k] as? Number)?.toDouble() }.sorted()
                if (vals.isEmpty()) null else {
                    val p10 = vals[((vals.size - 1) * 0.1).toInt()]
                    val p50 = vals[((vals.size - 1) * 0.5).toInt()]
                    val p90 = vals[((vals.size - 1) * 0.9).toInt()]
                    String.format(Locale.ROOT, "%s=%.3f/%.3f/%.3f", k, p10, p50, p90)
                }
            }.joinToString(" ")
            println("    EVIDENCE(p10/p50/p90): $statsLine")
        }
        printMetrics("SINGLE_STRICT(WRONG_CONFIRMED)", outcomes,
            isPredPos = { it.status == V8PsbmtStatus.WRONG_CONFIRMED })
        printMetrics("SINGLE_SOFT(WRONG|SUSPECT)", outcomes,
            isPredPos = { it.status == V8PsbmtStatus.WRONG_CONFIRMED || it.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED })
    }

    private fun printMetrics(
        label: String,
        outcomes: List<Pair<EvalCase, V8PsbmtResult>>,
        isPredPos: (V8PsbmtResult) -> Boolean
    ) {
        var tp = 0; var fp = 0; var fn = 0; var tn = 0
        for ((c, r) in outcomes) {
            val pred = isPredPos(r)
            if (c.expectedWrong && pred) tp++
            else if (!c.expectedWrong && pred) fp++
            else if (c.expectedWrong && !pred) fn++
            else tn++
        }
        val prec = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 0.0
        val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 0.0
        val f1 = if (prec + rec > 0) 2 * prec * rec / (prec + rec) else 0.0
        val fpr = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
        println(String.format(Locale.ROOT, "  %-30s TP=%3d FP=%3d FN=%3d TN=%3d P=%.4f R=%.4f F1=%.4f FPR=%.4f", label, tp, fp, fn, tn, prec, rec, f1, fpr))
    }

    private fun printSequenceReport(
        outcomes: List<Pair<SeqCase, V8SourceRunResult>>,
        elapsedMs: Long,
        stats: V8SemanticCacheStats,
        includeAllCategoriesInBoundary: Boolean = false
    ) {
        println("SEQUENCE_EVAL sequences=${outcomes.size} elapsedMs=$elapsedMs onnxRuns=${stats.onnxRuns} memHits=${stats.memoryHits}")
        var tp = 0; var fp = 0; var fn = 0; var tn = 0
        var tailExact = 0; var tailTotal = 0
        for ((seq, res) in outcomes) {
            val cNorm = res.marks.count { it.state == V8ChapterMarkState.NORMAL }
            val cInc = res.marks.count { it.state == V8ChapterMarkState.INCONCLUSIVE }
            val cWrong = res.marks.count { it.state == V8ChapterMarkState.WRONG }
            if (seq.expectedBoundaryOrdinal != null && (includeAllCategoriesInBoundary || seq.category == "SEQ_TAIL_CLUSTER")) {
                tailTotal++
                if (res.firstBadTailOrdinal == seq.expectedBoundaryOrdinal) tailExact++
            }
            for (m in res.marks) {
                val expWrong = m.chapterIndex in seq.expectedWrongIndices
                val predWrong = m.state == V8ChapterMarkState.WRONG
                if (expWrong && predWrong) tp++
                else if (!expWrong && predWrong) fp++
                else if (expWrong && !predWrong) fn++
                else tn++
            }
            println(String.format(Locale.ROOT, "  %-20s src=%-24s marks=%d NORMAL=%d INC=%d WRONG=%d boundary=%s(exp=%s)",
                seq.category, seq.request.sourceKey.take(24), res.marks.size, cNorm, cInc, cWrong,
                res.firstBadTailOrdinal?.toString() ?: "null", seq.expectedBoundaryOrdinal?.toString() ?: "null"))
        }
        val prec = if (tp + fp > 0) tp.toDouble() / (tp + fp) else 0.0
        val rec = if (tp + fn > 0) tp.toDouble() / (tp + fn) else 0.0
        val f1 = if (prec + rec > 0) 2 * prec * rec / (prec + rec) else 0.0
        val fpr = if (fp + tn > 0) fp.toDouble() / (fp + tn) else 0.0
        println(String.format(Locale.ROOT, "  SEQUENCE_OVERALL               TP=%3d FP=%3d FN=%3d TN=%3d P=%.4f R=%.4f F1=%.4f FPR=%.4f tailBoundaryExact=%d/%d",
            tp, fp, fn, tn, prec, rec, f1, fpr, tailExact, tailTotal))
    }

    private fun computeRocAuc(positives: List<Double>, negatives: List<Double>): Double {
        if (positives.isEmpty() || negatives.isEmpty()) return Double.NaN
        var wins = 0.0
        for (p in positives) {
            for (n in negatives) {
                wins += when {
                    p > n -> 1.0
                    p == n -> 0.5
                    else -> 0.0
                }
            }
        }
        return wins / (positives.size.toDouble() * negatives.size.toDouble())
    }

    private fun distSummary(values: List<Double>): String {
        if (values.isEmpty()) return "n=0"
        val s = values.sorted()
        val mean = values.sum() / values.size
        fun pct(p: Double) = s[((s.size - 1) * p).toInt().coerceIn(0, s.lastIndex)]
        return String.format(Locale.ROOT, "n=%4d mean=%.4f p10=%.4f p50=%.4f p90=%.4f", values.size, mean, pct(0.10), pct(0.50), pct(0.90))
    }

    private fun defaultModelAssetDir(): File {
        return listOf(
            File("app/src/main/assets/bge-small-zh-v1.5-onnx"),
            File("../app/src/main/assets/bge-small-zh-v1.5-onnx")
        ).firstOrNull { it.isDirectory } ?: File("app/src/main/assets/bge-small-zh-v1.5-onnx")
    }

    private class JvmHttpFetcher(
        connectTimeoutSeconds: Long = 4L,
        private val requestTimeoutSeconds: Long = 6L
    ) : HttpFetcher {
        private val client: HttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
            .build()

        override fun fetch(request: HttpRequest): HttpResponse {
            val builder = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create(request.url))
                .timeout(Duration.ofSeconds(requestTimeoutSeconds))
                .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
            request.headers.forEach { (k, v) -> builder.header(k, v) }
            if (request.method.equals("POST", ignoreCase = true)) {
                builder.POST(java.net.http.HttpRequest.BodyPublishers.ofString(request.body.orEmpty()))
                if (request.headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                    builder.header("Content-Type", "application/x-www-form-urlencoded")
                }
            } else {
                builder.GET()
            }
            val resp = client.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray())
            val charset = request.charset?.let { runCatching { Charset.forName(it) }.getOrNull() }
                ?: detectCharset(resp.body())
            return HttpResponse(finalUrl = resp.uri().toString(), body = String(resp.body(), charset))
        }

        private fun detectCharset(bytes: ByteArray): Charset {
            val head = String(bytes.copyOf(minOf(bytes.size, 2048)), Charsets.ISO_8859_1)
            return if (Regex("charset\\s*=\\s*[\"']?gb", RegexOption.IGNORE_CASE).containsMatchIn(head)) {
                Charset.forName("GB18030")
            } else {
                Charsets.UTF_8
            }
        }
    }

    private fun <T, R> parallelMapChunked(
        items: List<T>,
        workers: Int,
        block: (T) -> R
    ): List<R> {
        if (items.isEmpty()) return emptyList()
        if (workers <= 1 || items.size < workers * 2) return items.map(block)
        val chunkCount = (workers * 4).coerceAtMost(items.size)
        val chunkSize = (items.size + chunkCount - 1) / chunkCount
        @Suppress("UNCHECKED_CAST")
        val results = arrayOfNulls<Any?>(items.size)
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val tasks = ArrayList<Callable<Unit>>()
            var start = 0
            while (start < items.size) {
                val s = start
                val e = minOf(items.size, s + chunkSize)
                tasks.add(
                    Callable {
                        for (idx in s until e) {
                            results[idx] = block(items[idx])
                        }
                    }
                )
                start = e
            }
            val futures = pool.invokeAll(tasks)
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        @Suppress("UNCHECKED_CAST")
        return results.map { it as R }
    }

    private class PooledCachedBgeSemanticModel(
        private val modelFile: File,
        private val vocabFile: File,
        private val maxTokens: Int,
        private val workers: Int,
        private val cacheFile: File?
    ) : V8SemanticModel, V8SemanticCacheStatsProvider, AutoCloseable {
        private val modelFingerprint = "${modelFile.name}:${modelFile.length()}:${vocabFile.length()}:$maxTokens"
        private val cache = ConcurrentHashMap<Md5Key, V8DenseBgeVector>(8192)
        private val threadModels = CopyOnWriteArrayList<V8BgeSemanticModel>()
        private val localModel = ThreadLocal.withInitial {
            V8BgeSemanticModel(
                modelFile = modelFile,
                vocabFile = vocabFile,
                maxTokens = maxTokens,
                maxEmbeddingCacheEntries = 4,
                diskCacheDir = null,
                intraOpNumThreads = if (workers > 1) 2 else 0
            ).also { m -> threadModels.add(m) }
        }
        private val localRefCache = ThreadLocal.withInitial { V8ReferenceSemanticCache(::embed) }
        private val memoryHits = AtomicLong(0)
        private val diskHits = AtomicLong(0)
        private val onnxRuns = AtomicLong(0)
        private val newEntries = AtomicLong(0)

        init {
            if (cacheFile != null && cacheFile.isFile) {
                loadCacheFile(cacheFile)
            }
        }

        override fun build(
            referenceTexts: List<String>,
            currentText: String,
            futureTexts: List<String>,
            config: V8PsbmtConfig
        ): V8SemanticSpace {
            val reference = localRefCache.get().getOrBuild(referenceTexts, config)
            val allWindows = reference.referenceWindows +
                v8SlidingWindows(currentText.take(2_800), config.windowSize, config.windowStride, config.minWindowChars) +
                futureTexts.flatMap { text ->
                    v8SlidingWindows(text.take(2_800), config.windowSize, config.windowStride, config.minWindowChars)
                }
            val idf = v8BuildIdf(allWindows, config)
            return V8SemanticSpace(
                referenceWindows = reference.referenceWindows,
                referenceVectors = reference.referenceVectors,
                idf = idf,
                vectorizer = ::embed,
                config = config,
                referenceSelfSupports = reference.referenceSelfSupports,
                referenceWindowChapterIndexes = reference.referenceWindowChapterIndexes
            )
        }

        fun embed(text: String): V8DenseBgeVector {
            val key = Md5Key.of(text)
            cache[key]?.let { cached ->
                memoryHits.incrementAndGet()
                return cached
            }
            val computed = localModel.get().embed(text) as V8DenseBgeVector
            val existing = cache.putIfAbsent(key, computed)
            if (existing == null) {
                onnxRuns.incrementAndGet()
                newEntries.incrementAndGet()
                return computed
            }
            memoryHits.incrementAndGet()
            return existing
        }

        override fun cacheStats(): V8SemanticCacheStats {
            return V8SemanticCacheStats(
                memoryHits = memoryHits.get(),
                diskHits = diskHits.get(),
                onnxRuns = onnxRuns.get(),
                diskWrites = newEntries.get(),
                memoryEntries = cache.size
            )
        }

        override fun close() {
            threadModels.forEach { runCatching { it.close() } }
            threadModels.clear()
            if (cacheFile != null && newEntries.get() > 0L && cache.isNotEmpty()) {
                saveCacheFile(cacheFile)
            }
        }

        private fun loadCacheFile(file: File) {
            runCatching {
                DataInputStream(BufferedInputStream(file.inputStream(), 1 shl 16)).use { input ->
                    if (input.readInt() != CACHE_MAGIC) return
                    if (input.readInt() != CACHE_VERSION) return
                    val fp = input.readUTF()
                    if (fp != modelFingerprint) return
                    val count = input.readInt()
                    val md5 = ByteArray(16)
                    for (i in 0 until count) {
                        input.readFully(md5)
                        val dim = input.readInt()
                        if (dim <= 0 || dim > 4096) return
                        val values = DoubleArray(dim) { input.readFloat().toDouble() }
                        cache[Md5Key(md5.copyOf())] = V8DenseBgeVector(values)
                        diskHits.incrementAndGet()
                    }
                    println("Loaded ${cache.size} cached BGE embeddings from ${file.name}")
                }
            }.onFailure { err ->
                println("Ignoring unreadable BGE cache ${file.name}: ${err.message}")
            }
        }

        private fun saveCacheFile(file: File) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            DataOutputStream(BufferedOutputStream(tmp.outputStream(), 1 shl 16)).use { output ->
                output.writeInt(CACHE_MAGIC)
                output.writeInt(CACHE_VERSION)
                output.writeUTF(modelFingerprint)
                val snapshot = cache.entries.toList()
                output.writeInt(snapshot.size)
                for ((k, vec) in snapshot) {
                    output.write(k.bytes)
                    output.writeInt(vec.dimensions)
                    for (d in 0 until vec.dimensions) {
                        output.writeFloat(vec.valueAt(d).toFloat())
                    }
                }
            }
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
            println("Saved ${cache.size} BGE embeddings to ${file.name} (${file.length()} bytes)")
        }

        private class Md5Key(val bytes: ByteArray) {
            private val hash = bytes.contentHashCode()
            override fun hashCode(): Int = hash
            override fun equals(other: Any?): Boolean = other is Md5Key && bytes.contentEquals(other.bytes)

            companion object {
                private val localDigest = ThreadLocal.withInitial { MessageDigest.getInstance("MD5") }
                fun of(text: String): Md5Key {
                    val md = localDigest.get()
                    md.reset()
                    val textBytes = text.toByteArray(Charsets.UTF_8)
                    val lenBytes = ByteBuffer.allocate(4).putInt(text.length).array()
                    md.update(lenBytes)
                    md.update(textBytes)
                    return Md5Key(md.digest())
                }
            }
        }

        companion object {
            private const val CACHE_MAGIC = 0x56384243
            private const val CACHE_VERSION = 1
        }
    }

    private data class CandidateCorpusConfig(
        val quotas: Map<String, Int> = emptyMap(),
        val candidates: List<CandidateTitleEntry> = emptyList()
    )
    private data class CandidateTitleEntry(
        val title: String = "",
        val genre: String = ""
    )
    private data class WideSpanCandidateConfig(
        val targetBooks: Int = 40,
        val candidates: List<WideSpanCandidateEntry> = emptyList()
    )
    private data class WideSpanCandidateEntry(
        val title: String = "",
        val genre: String = "",
        val isToughClassic: Boolean = false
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
    private data class LiveFetchAnomaly(
        val bookTitle: String = "",
        val genre: String = "",
        val source: String = "",
        val anomalyType: String = "",
        val keptChapterIndex: Int = 0,
        val keptChapterTitle: String = "",
        val removedChapterIndex: Int = 0,
        val removedChapterTitle: String = "",
        val removedTextLength: Int = 0
    )
    private data class LiveFetchAnomalyReport(
        val outputCorpus: String = "",
        val totalAnomalies: Int = 0,
        val anomalies: List<LiveFetchAnomaly> = emptyList()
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

    private data class EvalCase(
        val category: String,
        val expectedWrong: Boolean,
        val previous: List<V8ChapterContext>,
        val current: V8ChapterContext,
        val next: List<V8ChapterContext>,
        val bookTitle: String = "",
        val genre: String = "",
        val donorBook: String = "",
        val cutoffFraction: Double? = null
    )

    private data class SeqCase(
        val category: String,
        val expectedWrongIndices: Set<Int>,
        val expectedBoundaryOrdinal: Int?,
        val request: V8SourceRunRequest
    )
}
