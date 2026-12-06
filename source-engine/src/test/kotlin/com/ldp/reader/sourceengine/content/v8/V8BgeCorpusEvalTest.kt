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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class V8BgeCorpusEvalTest {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    @Test
    fun evaluatesBgeAndDetectorOnRealMultiBookCorpus() {
        val corpusPath = System.getProperty("v8BgeEvalCorpus")
            ?: System.getenv("V8_BGE_EVAL_CORPUS")
        assumeTrue("set -Dv8BgeEvalCorpus or V8_BGE_EVAL_CORPUS to run BGE corpus eval", !corpusPath.isNullOrBlank())
        val corpusFile = File(corpusPath!!)
        assertTrue("missing corpus file: ${corpusFile.absolutePath}", corpusFile.isFile)

        val modelDirPath = System.getProperty("v8BgeEvalModelDir")
            ?: System.getenv("V8_BGE_EVAL_MODEL_DIR")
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

        println("=== V8_CORPUS_EVAL_START ===")
        println("MODEL_DIR=${modelDir.absolutePath} NAME_OR_PATH=$modelNameOrPath SIZE_BYTES=${modelFile.length()}")
        println("BOOKS=${validBooks.size} TOTAL_CHAPTERS=${validBooks.sumOf { it.chapters.size }}")
        validBooks.forEach { b ->
            println("  BOOK title=${b.title} genre=${b.genre} source=${b.source} chapters=${b.chapters.size}")
        }

        V8BgeSemanticModel(
            modelFile = modelFile,
            vocabFile = vocabFile,
            maxTokens = 224
        ).use { model ->
            // 1. Pairwise cosine distributions & ROC-AUC
            evaluatePairwiseCosines(model, validBooks, rng)

            // 2. Single-chapter V8PsbmtDetector evaluation
            val detector = V8PsbmtDetector(semanticModel = model)
            val cases = buildSingleChapterCases(validBooks, rng)
            assertTrue("expected >= 150 single-chapter cases, got ${cases.size}", cases.size >= 150)

            val statsBefore = model.cacheStats()
            val startedAt = System.currentTimeMillis()
            val singleOutcomes = cases.map { c ->
                val result = detector.detect(
                    V8PsbmtInput(
                        previousChapters = c.previous,
                        current = c.current,
                        nextChapters = c.next
                    )
                )
                c to result
            }
            val singleElapsedMs = System.currentTimeMillis() - startedAt
            val singleStats = model.cacheStats().deltaSince(statsBefore)
            printSingleChapterReport(singleOutcomes, singleElapsedMs, singleStats)

            // 3. End-to-end V8SourceChapterValidator + V8TailBoundarySelector sequence evaluation
            val validator = V8SourceChapterValidator(semanticModel = model)
            val sequences = buildSequenceCases(validBooks, rng)
            val seqBefore = model.cacheStats()
            val seqStartedAt = System.currentTimeMillis()
            val seqOutcomes = sequences.map { seq ->
                seq to validator.validate(seq.request)
            }
            val seqElapsedMs = System.currentTimeMillis() - seqStartedAt
            val seqStats = model.cacheStats().deltaSince(seqBefore)
            printSequenceReport(seqOutcomes, seqElapsedMs, seqStats)
        }
        println("=== V8_CORPUS_EVAL_END ===")
    }

    @Test
    fun fetchRealNovelCorpusWhenRequested() {
        val outPath = System.getenv("V8_BGE_FETCH_CORPUS")
        assumeTrue("set V8_BGE_FETCH_CORPUS=/path/to/corpus.json to fetch corpus", !outPath.isNullOrBlank())

        val sourceAsset = listOf(
            File("app/src/main/assets/source-engine/book-sources.json"),
            File("../app/src/main/assets/source-engine/book-sources.json")
        ).first { it.isFile }
        val imported = (LegadoSourceImporter().importJson(sourceAsset.readText(Charsets.UTF_8)) as EngineResult.Success).value
        val preferredHosts = listOf(
            "kk169.net", "kxwx.org", "luoxiadushu.com", "sangshixs.com",
            "qiqixs.net", "4xiaoshuo.info", "ymxshuwu.com", "xs177.com",
            "jiugangbi.com", "shenhuazhihou.com", "shuhaige.net", "wxscs.com",
            "cxbz958.info", "duwanjuan.com", "tycqxs.com"
        )
        val bookSources = (
            imported.sources.filter { s -> s.enabled && preferredHosts.any { h -> s.sourceUrl.contains(h) } } +
                imported.sources.filter { s -> s.enabled && preferredHosts.none { h -> s.sourceUrl.contains(h) } }.take(20)
            )
        println("Loaded ${bookSources.size} candidate BookSources for corpus fetch")

        val engine = LegadoSourceEngine(JvmHttpFetcher())
        val targets = listOf(
            "叩问仙道" to "xianxia",
            "凡人修仙传" to "xianxia",
            "诛仙" to "xianxia",
            "诡秘之主" to "western_fantasy",
            "三体" to "scifi",
            "我在精神病院学斩神" to "urban_supernatural",
            "青山" to "modern_romance",
            "夜无疆" to "eastern_fantasy",
            "大奉打更人" to "eastern_fantasy",
            "牧神记" to "eastern_fantasy",
            "剑来" to "xianxia",
            "道诡异仙" to "weird_fantasy"
        )

        val fetchedBooks = ArrayList<CorpusBook>()
        for ((title, genre) in targets) {
            if (fetchedBooks.size >= 8) break
            var chosen: CorpusBook? = null
            for (src in bookSources) {
                val searchRes = runCatching { engine.search(listOf(src), title, maxSources = 1) }.getOrNull()
                val match = (searchRes as? EngineResult.Success)?.value?.books
                    ?.firstOrNull { b -> b.name.replace(Regex("[（(].*"), "").trim() == title }
                    ?: continue
                val detailRes = runCatching { engine.getBookDetail(match) }.getOrNull()
                val detailed = (detailRes as? EngineResult.Success)?.value ?: continue
                val tocRes = runCatching { engine.getChapterList(detailed) }.getOrNull()
                val toc = (tocRes as? EngineResult.Success)?.value.orEmpty()
                if (toc.size < 25) continue

                val indices = ArrayList<Int>()
                val startIdx = if (src.sourceUrl.contains("kxwx.org")) {
                    9.coerceAtMost(toc.lastIndex)
                } else {
                    4.coerceAtMost(toc.lastIndex)
                }
                for (i in startIdx until minOf(startIdx + 22, toc.size)) indices.add(i)
                if (toc.size >= 90) {
                    val farStart = minOf(toc.size - 8, maxOf(45, toc.size / 2))
                    for (i in farStart until minOf(farStart + 6, toc.size)) {
                        if (i !in indices) indices.add(i)
                    }
                }
                val pool = Executors.newFixedThreadPool(6)
                val futures = indices.map { idx ->
                    pool.submit<CorpusChapter?> {
                        val ch = toc[idx]
                        val contentRes = runCatching { engine.getCleanContent(ch) }.getOrNull()
                        val text = (contentRes as? EngineResult.Success)?.value?.cleanedContent?.trim().orEmpty()
                        if (text.length >= 600 && !text.contains("Access denied", ignoreCase = true)) {
                            CorpusChapter(index = ch.index, title = ch.name, text = text)
                        } else {
                            null
                        }
                    }
                }
                pool.shutdown()
                pool.awaitTermination(60, TimeUnit.SECONDS)
                val fetchedChapters = futures.mapNotNull { runCatching { it.get() }.getOrNull() }
                val contiguousStartCount = indices.take(22).count { i -> fetchedChapters.any { it.index == i } }
                if (contiguousStartCount >= 14) {
                    chosen = CorpusBook(
                        title = title,
                        author = match.author,
                        genre = genre,
                        source = src.sourceName,
                        totalToc = toc.size,
                        chapters = fetchedChapters.sortedBy { it.index }
                    )
                    println("[FETCH_OK] $title [$genre] via ${src.sourceName}: ${fetchedChapters.size} chapters (toc=${toc.size})")
                    break
                } else {
                    println("[FETCH_MISS_CH] $title via ${src.sourceName}: toc=${toc.size}, contiguous=$contiguousStartCount")
                }
            }
            if (chosen != null) {
                fetchedBooks.add(chosen)
            } else {
                println("[FETCH_SKIP] $title")
            }
        }
        val outFile = File(outPath!!)
        outFile.parentFile?.mkdirs()
        outFile.writeText(gson.toJson(CorpusData(fetchedBooks)), Charsets.UTF_8)
        println("SAVED ${fetchedBooks.size} books, ${fetchedBooks.sumOf { it.chapters.size }} chapters to ${outFile.absolutePath}")
        assertTrue("need at least 6 real books fetched, got ${fetchedBooks.size}", fetchedBooks.size >= 6)
    }

    private fun evaluatePairwiseCosines(model: V8BgeSemanticModel, books: List<CorpusBook>, rng: Random) {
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
        for (i in books.indices) {
            for (j in i + 1 until books.size) {
                val b1 = books[i]
                val b2 = books[j]
                val target = if (b1.genre == b2.genre) sameGenreOtherPairs else crossGenreOtherPairs
                val sample1 = b1.chapters.shuffled(rng).take(6)
                val sample2 = b2.chapters.shuffled(rng).take(6)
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
                cases.add(EvalCase("NORMAL_CONSECUTIVE", expectedWrong = false, previous = prev, current = curr, next = next))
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
                cases.add(EvalCase("NORMAL_SCENE_JUMP", expectedWrong = false, previous = prev, current = curr, next = next))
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
                cases.add(EvalCase("WRONG_WHOLE_CROSS_GENRE", expectedWrong = true, previous = prev, current = curr, next = next))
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
                cases.add(EvalCase("WRONG_WHOLE_SAME_GENRE", expectedWrong = true, previous = prev, current = curr, next = next))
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
                cases.add(EvalCase("WRONG_SPLICED_CROSS_GENRE", expectedWrong = true, previous = prev, current = curr, next = next))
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
                cases.add(EvalCase("WRONG_SPLICED_SAME_GENRE", expectedWrong = true, previous = prev, current = curr, next = next))
            }
        }

        return cases
    }

    private fun buildSequenceCases(books: List<CorpusBook>, rng: Random): List<SeqCase> {
        val out = ArrayList<SeqCase>()
        val blocks = books.associateWith { contiguousWindow(it) }
        val cleanBooks = books.filter { blocks.getValue(it).size >= 15 }
        for (book in cleanBooks.take(6)) {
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
        stats: V8SemanticCacheStats
    ) {
        println("SEQUENCE_EVAL sequences=${outcomes.size} elapsedMs=$elapsedMs onnxRuns=${stats.onnxRuns} memHits=${stats.memoryHits}")
        var tp = 0; var fp = 0; var fn = 0; var tn = 0
        var tailExact = 0; var tailTotal = 0
        for ((seq, res) in outcomes) {
            val cNorm = res.marks.count { it.state == V8ChapterMarkState.NORMAL }
            val cInc = res.marks.count { it.state == V8ChapterMarkState.INCONCLUSIVE }
            val cWrong = res.marks.count { it.state == V8ChapterMarkState.WRONG }
            if (seq.category == "SEQ_TAIL_CLUSTER") {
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

    private class JvmHttpFetcher : HttpFetcher {
        private val client: HttpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(8))
            .build()

        override fun fetch(request: HttpRequest): HttpResponse {
            val builder = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create(request.url))
                .timeout(Duration.ofSeconds(10))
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
        val next: List<V8ChapterContext>
    )

    private data class SeqCase(
        val category: String,
        val expectedWrongIndices: Set<Int>,
        val expectedBoundaryOrdinal: Int?,
        val request: V8SourceRunRequest
    )
}
