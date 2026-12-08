package com.ldp.reader.sourceengine.content.v8

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.ldp.reader.sourceengine.EngineResult
import com.ldp.reader.sourceengine.legado.HttpFetcher
import com.ldp.reader.sourceengine.legado.HttpRequest
import com.ldp.reader.sourceengine.legado.HttpResponse
import com.ldp.reader.sourceengine.legado.LegadoSourceEngine
import com.ldp.reader.sourceengine.legado.LegadoSourceImporter
import com.ldp.reader.sourceengine.model.BookSource
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.nio.charset.Charset
import java.time.Duration
import java.util.Locale
import kotlin.math.max
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Real-world pirate sentence-soup and short-chapter diagnostic suite.
 * Skipped by default; run explicitly with V8_LIVE_DIAG_ACTION=FETCH_SAMPLES or EVAL.
 */
class V8LivePirateEvalTest {

    data class StoredChapter(
        val index: Int,
        val title: String,
        val text: String
    )

    data class KouwenTailFile(
        val title: String,
        val author: String = "",
        val source: String = "",
        val totalToc: Int = 0,
        val refIndexes: List<Int> = emptyList(),
        val chapters: List<StoredChapter> = emptyList()
    )

    data class SampleBook(
        val bookName: String,
        val author: String = "",
        val genre: String = "",
        val source: String = "",
        val totalToc: Int = 0,
        val chapters: List<StoredChapter> = emptyList(),
        val focusIndexes: List<Int> = emptyList(),
        val expectedLabel: String = "CHECK"
    )

    data class PirateSamplesBundle(
        val controls: MutableList<SampleBook> = ArrayList(),
        val livePirateBooks: MutableList<SampleBook> = ArrayList()
    )

    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    @Test
    fun runsLivePirateDiagnosticsWhenRequested() {
        val action = System.getenv("V8_LIVE_DIAG_ACTION")?.trim().orEmpty()
        assumeTrue("set V8_LIVE_DIAG_ACTION=FETCH_SAMPLES|EVAL to run", action.isNotEmpty())

        val scratchDir = File(
            System.getenv("V8_LIVE_SCRATCH_DIR")
                ?: "/Users/macbook/.gemini/antigravity/brain/47b61b96-5187-4266-86c2-6f153c73a550/scratch/v6_live_eval"
        )
        require(scratchDir.isDirectory) { "Missing scratch dir: ${scratchDir.absolutePath}" }

        when (action.uppercase(Locale.ROOT)) {
            "FETCH_SAMPLES" -> fetchLiveSamples(scratchDir)
            "EVAL", "EVAL_BASELINE", "EVAL_V6" -> evaluateBaseline(scratchDir)
            else -> error("Unsupported V8_LIVE_DIAG_ACTION=$action")
        }
    }

    private fun fetchLiveSamples(scratchDir: File) {
        val sourcesFile = firstExisting(
            "app/src/main/assets/source-engine/book-sources.json",
            "../app/src/main/assets/source-engine/book-sources.json"
        )
        val importResult = LegadoSourceImporter().importJson(sourcesFile.readText(Charsets.UTF_8))
        val sources = (importResult as EngineResult.Success).value.sources
        val engine = LegadoSourceEngine(DirectJvmHttpFetcher(connectSeconds = 6L, readSeconds = 10L))

        val samplesFile = File(scratchDir, "real_pirate_samples.json")
        val bundle = if (samplesFile.isFile) {
            gson.fromJson(samplesFile.readText(Charsets.UTF_8), PirateSamplesBundle::class.java)
                ?: PirateSamplesBundle()
        } else {
            PirateSamplesBundle()
        }

        val specs = listOf(
            LiveFetchSpec("红尘尸仙", "douyinxs", expectedLabel = "CHECK", tailCount = 24),
            LiveFetchSpec("叩问仙道", "23.225.143.232", expectedLabel = "PAGINATED_CONTROL", tailCount = 14),
            LiveFetchSpec("我在修仙界万古长青", "xbotaodz", expectedLabel = "CHECK", tailCount = 16),
            LiveFetchSpec("成尊", "xbotaodz", expectedLabel = "CHECK", tailCount = 16),
            LiveFetchSpec("大道无门", "xbotaodz", expectedLabel = "CHECK", tailCount = 16)
        )

        val fetched = ArrayList<SampleBook>()
        for (spec in specs) {
            val matchedSources = sources.filter { src ->
                src.enabled && (src.sourceUrl.contains(spec.sourceHint, ignoreCase = true) ||
                    src.sourceName.contains(spec.sourceHint, ignoreCase = true))
            }
            if (matchedSources.isEmpty()) {
                println("SKIP_NO_SOURCE ${spec.bookName} hint=${spec.sourceHint}")
                continue
            }
            val sample = fetchSingleLiveBook(engine, matchedSources, spec)
            if (sample != null) {
                fetched.add(sample)
                println("FETCHED ${sample.bookName} src=${sample.source} totalToc=${sample.totalToc} chapters=${sample.chapters.size} focus=${sample.focusIndexes}")
            } else {
                println("FETCH_FAILED ${spec.bookName} hint=${spec.sourceHint}")
            }
        }

        val keepExisting = bundle.livePirateBooks.filter { old ->
            fetched.none { it.bookName == old.bookName && it.source == old.source }
        }
        bundle.livePirateBooks.clear()
        bundle.livePirateBooks.addAll(keepExisting)
        bundle.livePirateBooks.addAll(fetched)
        samplesFile.writeText(gson.toJson(bundle), Charsets.UTF_8)
        println("UPDATED ${samplesFile.absolutePath} livePirateBooks=${bundle.livePirateBooks.size}")
    }

    private data class LiveFetchSpec(
        val bookName: String,
        val sourceHint: String,
        val expectedLabel: String,
        val tailCount: Int
    )

    private fun fetchSingleLiveBook(
        engine: LegadoSourceEngine,
        sources: List<BookSource>,
        spec: LiveFetchSpec
    ): SampleBook? {
        for (source in sources) {
            val searchRes = engine.search(listOf(source), spec.bookName, maxSources = 1, maxResultsPerSource = 6)
            val books = (searchRes as? EngineResult.Success)?.value?.books.orEmpty()
            val chosenBook = books.firstOrNull { it.name.trim() == spec.bookName }
                ?: books.firstOrNull { it.name.contains(spec.bookName) }
                ?: continue
            val detail = (engine.getBookDetail(chosenBook) as? EngineResult.Success)?.value ?: continue
            val toc = (engine.getChapterList(detail, maxTocPages = 8) as? EngineResult.Success)?.value.orEmpty()
            if (toc.size < 20) continue

            val refIdx = listOf(4, 6, 8, 10, 12, 15, 18, 22).filter { it in toc.indices }.ifEmpty {
                (0 until minOf(8, toc.size)).toList()
            }
            val tailStart = max(refIdx.lastOrNull()?.plus(1) ?: 0, toc.size - spec.tailCount)
            val tailIdx = (tailStart until toc.size).toList()
            val wantIndexes = (refIdx + tailIdx).distinct().sorted()
            val fetchedChapters = ArrayList<StoredChapter>()
            for (idx in wantIndexes) {
                val ch = toc[idx]
                val cleanRes = engine.getCleanContent(ch, expectedChapterTitle = ch.name)
                if (cleanRes is EngineResult.Success) {
                    val body = cleanRes.value.cleanedContent
                    if (body.isNotBlank()) {
                        fetchedChapters.add(StoredChapter(idx, ch.name, body))
                    }
                }
            }
            if (fetchedChapters.size >= 6) {
                val hostLabel = V8CrossSourceVerifier.normalizeHost(source.sourceUrl).ifBlank { source.sourceUrl }
                return SampleBook(
                    bookName = chosenBook.name,
                    author = detail.author.ifBlank { chosenBook.author },
                    source = "${source.sourceName}($hostLabel)",
                    totalToc = toc.size,
                    chapters = fetchedChapters,
                    focusIndexes = tailIdx,
                    expectedLabel = spec.expectedLabel
                )
            }
        }
        return null
    }

    private fun evaluateBaseline(scratchDir: File) {
        val modelDir = firstExistingDir(
            "app/src/main/assets/bge-small-zh-v1.5-onnx",
            "../app/src/main/assets/bge-small-zh-v1.5-onnx"
        )
        val modelFile = File(modelDir, "model_quantized.onnx")
        val vocabFile = File(modelDir, "vocab.txt")
        val cacheDir = File(scratchDir, "bge_live_cache").apply { mkdirs() }

        val outFile = File(
            System.getenv("V8_LIVE_DUMP_OUT")
                ?: File(scratchDir, "v5_baseline_dump.txt").absolutePath
        )

        val semanticModel = V8BgeSemanticModel(
            modelFile = modelFile,
            vocabFile = vocabFile,
            maxTokens = 224,
            maxEmbeddingCacheEntries = 8192,
            diskCacheDir = cacheDir
        )
        val dump = StringBuilder()

        try {
            val validator = V8SourceChapterValidator(semanticModel = semanticModel)

            // 1. Kouwen 2825..2985 evaluation
            val kouwenFile = File(scratchDir, "kouwen_real_full_tail.json")
            val kouwen = gson.fromJson(kouwenFile.readText(Charsets.UTF_8), KouwenTailFile::class.java)
            val targetIndexes = kouwen.chapters
                .map { it.index }
                .filter { it >= 2825 }
                .sorted()
            val refSet = kouwen.refIndexes.toSet()

            val kouwenLogs = ArrayList<String>()
            val kwRes = validator.validate(
                V8SourceRunRequest(
                    title = kouwen.title,
                    author = kouwen.author,
                    sourceKey = kouwen.source.ifBlank { "xbotaodz" },
                    chapters = kouwen.chapters.map { V8ChapterInput(it.index, it.title, it.text) },
                    markableChapterIndexes = targetIndexes.toSet(),
                    contextChapterIndexes = refSet,
                    diagnosticSink = V8DiagnosticSink { line -> kouwenLogs.add(line) }
                )
            )
            val marksByIdx = kwRes.marks.associateBy { it.chapterIndex }
            val textByIdx = kouwen.chapters.associateBy { it.index }

            var tp = 0
            var fpWrong = 0
            var fpInc = 0
            var tn = 0
            var fn = 0
            var fnShort1200 = 0
            var fnMid1950 = 0
            var nonStoryChecked = 0
            val sidePovStatus = ArrayList<String>()

            val refTextsForDiag = kouwen.refIndexes.mapNotNull { textByIdx[it]?.text }
            val diagCast = V8BookCastProfile.build(refTextsForDiag, bookTitle = kouwen.title)
            val diagWorld = V8WorldFingerprint.build(refTextsForDiag, diagCast.members.mapTo(HashSet()) { it.name })
            val diagSalient = V8SalientNgramProfile.build(refTextsForDiag)
            val refLenSorted = refTextsForDiag.map { it.length }.sorted()
            val diagPeerLen = refLenSorted.getOrNull(refLenSorted.size / 2)

            dump.appendLine("=== KOUWEN_REAL_TAIL (refs=${refSet.size}, targets=${targetIndexes.size}) ===")
            for (idx in targetIndexes) {
                val ch = textByIdx.getValue(idx)
                val mark = marksByIdx[idx]
                val expected = expectedKouwenLabel(idx)
                val state = mark?.state ?: V8ChapterMarkState.INCONCLUSIVE
                val reasons = mark?.reasons?.joinToString("|").orEmpty()
                val diagLine = kouwenLogs.lastOrNull { it.contains(" idx=$idx ") || it.contains(" chapterIndex=$idx ") }
                val psbmtLine = kouwenLogs.lastOrNull {
                    it.startsWith("v8.psbmt") && (it.contains(" idx=$idx ") || it.contains(" chapter=$idx ") || it.contains(" chapterIndex=$idx "))
                }
                val isShort = ch.text.length < 1500
                when (expected) {
                    "NON_STORY" -> nonStoryChecked++
                    "NORMAL" -> when (state) {
                        V8ChapterMarkState.NORMAL -> tn++
                        V8ChapterMarkState.WRONG, V8ChapterMarkState.BAD_EXTRACTION -> fpWrong++
                        else -> fpInc++
                    }
                    "WRONG" -> if (state == V8ChapterMarkState.WRONG || state == V8ChapterMarkState.BAD_EXTRACTION) {
                        tp++
                    } else {
                        fn++
                        if (isShort) fnShort1200++ else fnMid1950++
                    }
                }
                if (idx in setOf(2948, 2950, 2951)) {
                    sidePovStatus.add("$idx(${ch.title})=$state[$reasons]")
                }
                if (expected == "WRONG" && state != V8ChapterMarkState.WRONG ||
                    expected == "NORMAL" && state != V8ChapterMarkState.NORMAL ||
                    idx in setOf(2825, 2839, 2840, 2841, 2842, 2843, 2886, 2891, 2901, 2918, 2919, 2920, 2931, 2932, 2948, 2950, 2951, 2978, 2979, 2984, 2985)
                ) {
                    val soup = V8FragmentCoherenceAnalyzer.analyze(
                        chapterTitle = ch.title,
                        cleanedBody = ch.text.replace(Regex("[\r\n]+"), ""),
                        keptLines = ch.text.lines().map { it.trim() }.filter { it.isNotBlank() },
                        keptLineOffsets = run {
                            val ls = ch.text.lines().map { it.trim() }.filter { it.isNotBlank() }
                            val offs = ArrayList<Int>(ls.size); var c = 0; ls.forEach { offs.add(c); c += it.length }; offs
                        },
                        castProfile = diagCast,
                        worldFingerprint = diagWorld,
                        salientProfile = diagSalient,
                        peerMedianLength = diagPeerLen
                    )
                    val soupInfo = "soup(${soup.reasonSummary},hb=${soup.hardBreak}@${soup.hardBreakOffset},rep=${"%.3f".format(soup.tailRepeatRatio)},rep3=${"%.3f".format(soup.tailRepeat3Ratio)},mpr=${"%.2f".format(soup.maxBigramParaRatio)},jmp=${"%.2f".format(soup.adjJumpRatio)},tCast=${"%.1f".format(soup.tailOwnCastScore)},tW=${soup.tailOwnWorldHits})"
                    dump.appendLine(
                        "KW[$idx] exp=$expected got=$state len=${ch.text.length} lines=${ch.text.lines().count { it.isNotBlank() }} " +
                            "$soupInfo reasons=[$reasons] title=${ch.title} ${psbmtLine ?: ""} ${diagLine ?: ""}"
                    )
                }
            }
            val totalWrong = tp + fn
            val totalClean = tn + fpWrong + fpInc
            val recall = if (totalWrong > 0) tp * 100.0 / totalWrong else 0.0
            val fprWrong = if (totalClean > 0) fpWrong * 100.0 / totalClean else 0.0
            val kouwenSummary = String.format(
                Locale.ROOT,
                "KOUWEN_METRICS TP=%d/%d (recall=%.1f%%, FN_1170=%d, FN_1950=%d) FP_WRONG=%d/%d (%.1f%%) FP_INC=%d NON_STORY=%d sidePOV=%s",
                tp, totalWrong, recall, fnShort1200, fnMid1950, fpWrong, totalClean, fprWrong, fpInc, nonStoryChecked, sidePovStatus.joinToString(", ")
            )
            dump.appendLine(kouwenSummary)
            println(kouwenSummary)

            // Dump unique v8.cast log lines too
            kouwenLogs.filter { it.startsWith("v8.cast") || it.startsWith("v8.validate") }.take(6).forEach {
                dump.appendLine("LOG: $it")
            }

            // 2. Simulate full tail-search session across Kouwen 2986 chapters
            val paddedChapters = (0 until kouwen.totalToc.coerceAtLeast(2986)).map { idx ->
                val title = textByIdx[idx]?.title ?: "第${idx + 1}章"
                V8ValidationChapter(idx, title)
            }
            val session = V8TailBoundarySearchSession(chapters = paddedChapters, batchSize = 16)
            val simulatedLengthMap = paddedChapters.associate { ch ->
                ch.index to (textByIdx[ch.index]?.text?.length ?: 4140)
            }
            session.recordChapterLengths(simulatedLengthMap, referenceMedianLength = 4140)
            val probedSequence = ArrayList<String>()
            while (true) {
                val batch = session.nextBatch() ?: break
                val batchMarks = batch.targetIndexes.map { idx ->
                    val realMark = marksByIdx[idx]
                    if (realMark != null) {
                        realMark
                    } else {
                        V8ChapterMarkResult(idx, paddedChapters[idx].title, V8ChapterMarkState.NORMAL, 0.99, null, null, null, listOf("sim_clean_prefix"))
                    }
                }
                probedSequence.add("${batch.phase}:${batch.targetIndexes.map { "$it->${batchMarks.first { m -> m.chapterIndex == it }.state}" }}")
                session.acceptBatch(batch.targetIndexes, batchMarks)
            }
            val stabilized = V8TailBoundarySelector.stabilize(session.mergedPlanningMarks)
            val boundary = V8TailBoundarySelector.firstCredibleBadTailIndex(stabilized)
            val afterSuffix = V8TailBoundarySelector.extrapolateBadTailSuffix(paddedChapters, stabilized, boundary)
            val afterBlocks = V8TailBoundarySelector.extrapolateInteriorBadBlocks(paddedChapters, afterSuffix)
            val wrongDetectedInSearch = afterBlocks.count { it.state == V8ChapterMarkState.WRONG || it.state == V8ChapterMarkState.BAD_EXTRACTION }
            val extrapolatedBadIn2840_2931 = (2840..2931).count { idx ->
                idx != 2842 && afterBlocks.firstOrNull { it.chapterIndex == idx }?.state in setOf(V8ChapterMarkState.WRONG, V8ChapterMarkState.BAD_EXTRACTION)
            }
            val cleanKeptIn2932_2978 = (2932..2978).count { idx ->
                afterBlocks.firstOrNull { it.chapterIndex == idx }?.state !in setOf(V8ChapterMarkState.WRONG, V8ChapterMarkState.BAD_EXTRACTION)
            }
            val tailBad2979_2985 = (2979..2985).count { idx ->
                afterBlocks.firstOrNull { it.chapterIndex == idx }?.state == V8ChapterMarkState.WRONG
            }
            val sessionSummary = "KOUWEN_TAIL_SESSION earlyStopped=${session.earlyStoppedClean} probed=${session.probedTargetIndexes.size} firstBadTail=$boundary totalWrongAfterExtrap=$wrongDetectedInSearch block2840_2931=$extrapolatedBadIn2840_2931/91 clean2932_2978=$cleanKeptIn2932_2978/47 tail2979_2985=$tailBad2979_2985/7"
            dump.appendLine(sessionSummary)
            probedSequence.forEach { dump.appendLine("  BATCH $it") }
            println(sessionSummary)

            // 3. Controls & live pirate samples
            val samplesFile = File(scratchDir, "real_pirate_samples.json")
            if (samplesFile.isFile) {
                val bundle = gson.fromJson(samplesFile.readText(Charsets.UTF_8), PirateSamplesBundle::class.java)
                evaluateSampleList("CONTROLS", bundle.controls, validator, dump)
                evaluateSampleList("LIVE_PIRATE_BOOKS", bundle.livePirateBooks, validator, dump)
            }

            outFile.writeText(dump.toString(), Charsets.UTF_8)
            println("WROTE_DUMP ${outFile.absolutePath} bytes=${outFile.length()}")
        } finally {
            semanticModel.close()
        }
    }

    private fun evaluateSampleList(
        label: String,
        books: List<SampleBook>,
        validator: V8SourceChapterValidator,
        dump: StringBuilder
    ) {
        dump.appendLine("\n=== $label (${books.size} books) ===")
        for (book in books) {
            if (book.chapters.size < 4) continue
            val sorted = book.chapters.sortedBy { it.index }
            val focusSet = book.focusIndexes.toSet().filter { idx -> sorted.any { it.index == idx } }.toSet()
            val targetSet = if (focusSet.isNotEmpty()) focusSet else setOf(sorted.last().index)
            val contextSet = sorted.filter { it.index !in targetSet }.map { it.index }.toSet()
            if (contextSet.isEmpty()) continue
            val logs = ArrayList<String>()
            val res = validator.validate(
                V8SourceRunRequest(
                    title = book.bookName,
                    author = book.author,
                    sourceKey = book.source.ifBlank { "sample" },
                    chapters = sorted.map { V8ChapterInput(it.index, it.title, it.text) },
                    markableChapterIndexes = targetSet,
                    contextChapterIndexes = contextSet,
                    diagnosticSink = V8DiagnosticSink { logs.add(it) }
                )
            )
            val textByIdx = sorted.associateBy { it.index }
            val summary = "${book.bookName} (${book.expectedLabel}, targets=${targetSet.size}): " +
                res.marks.joinToString(", ") { m -> "${m.chapterIndex}(len=${textByIdx[m.chapterIndex]?.text?.length})=${m.state}" }
            println("$label -> $summary")
            dump.appendLine(summary)
            res.marks.forEach { m ->
                dump.appendLine("  [${m.chapterIndex}] state=${m.state} len=${textByIdx[m.chapterIndex]?.text?.length} reasons=${m.reasons} title=${m.chapterTitle}")
            }
            logs.filter { it.startsWith("v8.cast") }.take(2).forEach { dump.appendLine("  CAST: $it") }
        }
    }

    private fun expectedKouwenLabel(idx: Int): String = when {
        idx == 2842 -> "NON_STORY"
        idx in 2840..2931 -> "WRONG"
        idx >= 2979 -> "WRONG"
        else -> "NORMAL"
    }

    private fun firstExisting(vararg paths: String): File {
        return paths.map(::File).firstOrNull { it.isFile } ?: File(paths.first())
    }

    private fun firstExistingDir(vararg paths: String): File {
        return paths.map(::File).firstOrNull { it.isDirectory } ?: File(paths.first())
    }

    private class DirectJvmHttpFetcher(
        connectSeconds: Long = 5L,
        private val readSeconds: Long = 8L
    ) : HttpFetcher {
        private val client: HttpClient = HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(connectSeconds))
            .build()

        override fun fetch(request: HttpRequest): HttpResponse {
            val builder = java.net.http.HttpRequest.newBuilder()
                .uri(safeUri(request.url))
                .timeout(Duration.ofSeconds(readSeconds))
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                )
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

        private fun safeUri(rawUrl: String): URI {
            val clean = rawUrl.substringBefore('#').trim().replace(" ", "%20")
            return runCatching { URI.create(clean) }.getOrElse {
                val sb = StringBuilder(clean.length * 2)
                clean.forEach { ch ->
                    if (ch.code in 0x21..0x7E && ch !in "<>\"{}|\\^`") {
                        sb.append(ch)
                    } else {
                        ch.toString().toByteArray(Charsets.UTF_8).forEach { b ->
                            sb.append('%').append("%02X".format(b.toInt() and 0xFF))
                        }
                    }
                }
                URI.create(sb.toString())
            }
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
}
