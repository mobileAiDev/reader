package com.ldp.reader.sourceengine.content.proofread

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.gson.JsonParser
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp

data class ProofreadThresholds(
    val charEditMargin: Float = 1.35f,
    val plainCharExtraMargin: Float = 0.55f,
    val windowGateProbThresh: Float = 0.25f,
    val bioEditProbThresh: Float = 0.52f,
    val boundaryEditProbThresh: Float = 0.52f,
    val maxSeqLen: Int = ProofreadTokenizer.DEFAULT_MAX_SEQ_LEN,
    val maxCandidates: Int = ProofreadTokenizer.DEFAULT_MAX_CANDIDATES
) {
    companion object {
        fun fromConfigFile(configFile: File, defaults: ProofreadThresholds = ProofreadThresholds()): ProofreadThresholds {
            if (!configFile.isFile) return defaults
            val root = JsonParser.parseString(configFile.readText(Charsets.UTF_8)).asJsonObject
            val obj = if (root.has("thresholds") && root.get("thresholds").isJsonObject) {
                root.getAsJsonObject("thresholds")
            } else {
                root
            }
            fun readFloat(key: String, def: Float): Float =
                obj.get(key)?.takeIf { !it.isJsonNull }?.asFloat ?: def
            fun readInt(key: String, def: Int): Int =
                obj.get(key)?.takeIf { !it.isJsonNull }?.asInt ?: def
            return ProofreadThresholds(
                charEditMargin = readFloat("char_edit_margin", defaults.charEditMargin),
                plainCharExtraMargin = readFloat("plain_char_extra_margin", defaults.plainCharExtraMargin),
                windowGateProbThresh = readFloat("window_gate_prob_thresh", defaults.windowGateProbThresh),
                bioEditProbThresh = readFloat("bio_edit_prob_thresh", defaults.bioEditProbThresh),
                boundaryEditProbThresh = readFloat("boundary_edit_prob_thresh", defaults.boundaryEditProbThresh),
                maxSeqLen = readInt("max_seq_len", defaults.maxSeqLen),
                maxCandidates = readInt("max_candidates", defaults.maxCandidates)
            )
        }
    }
}

data class ChapterProofreadResult(
    val text: String,
    val changed: Boolean,
    val windowCount: Int,
    val changedWindowCount: Int,
    val charEditCount: Int,
    val bioDeleteTokenCount: Int,
    val boundaryEditCount: Int,
    val latencyMs: Long
)

interface ChapterProofreader {
    fun proofreadChapter(
        rawText: String,
        chapterTitle: String = "",
        bookName: String = "",
        author: String = "",
        protectedTerms: Collection<String> = emptyList()
    ): ChapterProofreadResult
}

/**
 * ONNX Runtime JVM/Android engine for `NovelProofread-6L` (`novel_proofread_6l.int8.onnx`).
 *
 * Parity-verified against `decode_onnx_compact_single` in `ml/eval/challenge_proofread_1500_real_books_g4.py`.
 */
class NovelProofreadOnnxModel(
    modelFile: File,
    vocabFile: File,
    confusionTablesFile: File,
    configFile: File = File(modelFile.parentFile, "config.json"),
    intraOpNumThreads: Int = 0,
    val thresholds: ProofreadThresholds = ProofreadThresholds.fromConfigFile(configFile)
) : ChapterProofreader, AutoCloseable {

    private val tokenizer: ProofreadTokenizer
    private val pinyinCandidatesMap: Map<String, IntArray>
    private val charConfusionMap: Map<Char, IntArray>
    private val environment: OrtEnvironment
    private val session: OrtSession
    private val closed = AtomicBoolean(false)

    init {
        require(modelFile.isFile) { "NovelProofread ONNX file missing: ${modelFile.absolutePath}" }
        require(vocabFile.isFile) { "NovelProofread vocab file missing: ${vocabFile.absolutePath}" }
        require(confusionTablesFile.isFile) {
            "NovelProofread confusion tables missing: ${confusionTablesFile.absolutePath}"
        }
        tokenizer = ProofreadTokenizer.fromVocabFile(vocabFile)
        val (pyMap, cfMap) = loadConfusionTables(confusionTablesFile, tokenizer, thresholds.maxCandidates)
        pinyinCandidatesMap = pyMap
        charConfusionMap = cfMap

        environment = OrtEnvironment.getEnvironment()
        session = OrtSession.SessionOptions().use { options ->
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setMemoryPatternOptimization(false)
            options.setCPUArenaAllocator(false)
            options.setInterOpNumThreads(1)
            if (intraOpNumThreads > 0) {
                options.setIntraOpNumThreads(intraOpNumThreads)
            }
            environment.createSession(modelFile.absolutePath, options)
        }
        val missingIn = REQUIRED_INPUTS - session.inputNames
        val missingOut = REQUIRED_OUTPUTS - session.outputNames
        require(missingIn.isEmpty() && missingOut.isEmpty()) {
            "NovelProofread ONNX I/O mismatch: missingIn=$missingIn, missingOut=$missingOut"
        }
    }

    fun proofreadWindow(
        rawWindow: String,
        protectedTerms: Collection<String> = emptyList(),
        explicitLockSpans: List<Pair<Int, Int>>? = null
    ): ChapterProofreadResult {
        check(!closed.get()) { "NovelProofreadOnnxModel has been closed" }
        if (rawWindow.isBlank()) {
            return ChapterProofreadResult(rawWindow, false, 0, 0, 0, 0, 0, 0L)
        }
        val t0 = System.nanoTime()
        val locks = explicitLockSpans ?: ProofreadEntityLocker.computeEntityLockSpans(rawWindow, protectedTerms)
        val enc = tokenizer.encodeFoldedWindow(
            rawText = rawWindow,
            pinyinCandidatesMap = pinyinCandidatesMap,
            charConfusionMap = charConfusionMap,
            entityLockOrigSpans = locks,
            maxCandidates = thresholds.maxCandidates,
            maxSeqLen = thresholds.maxSeqLen
        )
        val l = enc.inputIds.size
        if (l <= 2) {
            return ChapterProofreadResult(rawWindow, false, 1, 0, 0, 0, 0, 0L)
        }

        val k = thresholds.maxCandidates
        val inputIdsLong = LongArray(l) { enc.inputIds[it].toLong() }
        val attnMaskLong = LongArray(l) { 1L }
        val clueIdsLong = LongArray(l) { enc.clueTypeIds[it].toLong() }
        val candFlatLong = LongArray(l * k)
        for (i in 0 until l) {
            val row = enc.candidateIds[i]
            val base = i * k
            for (j in 0 until k) {
                candFlatLong[base + j] = row[j].toLong()
            }
        }

        val inputs = LinkedHashMap<String, OnnxTensor>(4)
        return try {
            inputs[IN_INPUT_IDS] = OnnxTensor.createTensor(environment, LongBuffer.wrap(inputIdsLong), longArrayOf(1L, l.toLong()))
            inputs[IN_ATTENTION_MASK] = OnnxTensor.createTensor(environment, LongBuffer.wrap(attnMaskLong), longArrayOf(1L, l.toLong()))
            inputs[IN_CLUE_TYPE_IDS] = OnnxTensor.createTensor(environment, LongBuffer.wrap(clueIdsLong), longArrayOf(1L, l.toLong()))
            inputs[IN_CANDIDATE_IDS] = OnnxTensor.createTensor(environment, LongBuffer.wrap(candFlatLong), longArrayOf(1L, l.toLong(), k.toLong()))

            session.run(inputs).use { result ->
                val candMlm = readFloatTensor(result, OUT_CAND_MLM_LOGITS, l * k)
                val origMlm = readFloatTensor(result, OUT_ORIG_MLM_LOGIT, l)
                val fullTop1 = readLongTensor(result, OUT_FULL_MASK_TOP1_ID, l)
                val bioLogits = readFloatTensor(result, OUT_BIO_LOGITS, l * NUM_BIO_CLASSES)
                val bndLogits = readFloatTensor(result, OUT_BOUNDARY_LOGITS, l * NUM_BND_CLASSES)
                val structLogits = readFloatTensor(result, OUT_STRUCT_LOGITS, l * NUM_STRUCT_CLASSES)
                val needsEditLogit = readFloatTensor(result, OUT_NEEDS_EDIT_LOGIT, 1)[0]

                val (rawMlm, rawBio, rawBnd) = decodeCompactSingle(
                    enc = enc,
                    candMlm = candMlm,
                    origMlm = origMlm,
                    fullTop1 = fullTop1,
                    bioLogits = bioLogits,
                    bndLogits = bndLogits,
                    structLogits = structLogits,
                    needsEditLogit = needsEditLogit
                )
                val (pm, pb, pbn) = tokenizer.cohereAndGuardSlotPredictions(enc, rawMlm, rawBio, rawBnd)
                val outText = tokenizer.applyPredictionsToRawText(enc, pm, pb, pbn)

                var charEdits = 0
                var bioDels = 0
                var bndEdits = 0
                for (idx in 1 until (l - 1)) {
                    if (pb[idx] != 0) {
                        bioDels += 1
                    } else {
                        if (pm[idx] != enc.inputIds[idx]) charEdits += 1
                        if (pbn[idx] != 0) bndEdits += 1
                    }
                }
                val changed = outText != rawWindow
                val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
                ChapterProofreadResult(
                    text = outText,
                    changed = changed,
                    windowCount = 1,
                    changedWindowCount = if (changed) 1 else 0,
                    charEditCount = charEdits,
                    bioDeleteTokenCount = bioDels,
                    boundaryEditCount = bndEdits,
                    latencyMs = elapsedMs
                )
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    override fun proofreadChapter(
        rawText: String,
        chapterTitle: String,
        bookName: String,
        author: String,
        protectedTerms: Collection<String>
    ): ChapterProofreadResult {
        check(!closed.get()) { "NovelProofreadOnnxModel has been closed" }
        if (rawText.isBlank()) {
            return ChapterProofreadResult(rawText, false, 0, 0, 0, 0, 0, 0L)
        }
        val t0 = System.nanoTime()
        val extraProtected = buildList {
            addAll(protectedTerms)
            if (bookName.length >= 2) add(bookName.trim())
            if (author.length >= 2) add(author.trim())
        }

        val segments = sliceLosslessChapterWindows(rawText, targetChars = 320, maxChars = 410)
        if (segments.isEmpty()) {
            return ChapterProofreadResult(rawText, false, 0, 0, 0, 0, 0, 0L)
        }

        val outBuilder = StringBuilder(rawText.length + 32)
        var winCount = 0
        var changedWins = 0
        var totalCharEdits = 0
        var totalBioDels = 0
        var totalBndEdits = 0

        segments.forEachIndexed { index, seg ->
            val winRes = proofreadWindow(seg.body, extraProtected)
            winCount += 1
            if (winRes.changed) changedWins += 1
            totalCharEdits += winRes.charEditCount
            totalBioDels += winRes.bioDeleteTokenCount
            totalBndEdits += winRes.boundaryEditCount

            if (winRes.text.isEmpty() && seg.body.isNotEmpty()) {
                // Entire window was deleted as pure ad / author PS: drop its trailing single newline separator cleanly.
                if (index == segments.lastIndex && outBuilder.endsWith('\n')) {
                    outBuilder.setLength(outBuilder.length - 1)
                }
            } else {
                outBuilder.append(winRes.text)
                outBuilder.append(seg.trailingSeparator)
            }
        }

        val finalOut = outBuilder.toString()
        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        return ChapterProofreadResult(
            text = finalOut,
            changed = finalOut != rawText,
            windowCount = winCount,
            changedWindowCount = changedWins,
            charEditCount = totalCharEdits,
            bioDeleteTokenCount = totalBioDels,
            boundaryEditCount = totalBndEdits,
            latencyMs = elapsedMs
        )
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            session.close()
        }
    }

    private fun decodeCompactSingle(
        enc: FoldedProofreadEncoding,
        candMlm: FloatArray,
        origMlm: FloatArray,
        fullTop1: LongArray,
        bioLogits: FloatArray,
        bndLogits: FloatArray,
        structLogits: FloatArray,
        needsEditLogit: Float
    ): Triple<IntArray, IntArray, IntArray> {
        val l = enc.inputIds.size
        val k = thresholds.maxCandidates
        val clippedNe = needsEditLogit.coerceIn(-30f, 30f)
        val winProb = (1.0 / (1.0 + exp(-clippedNe.toDouble()))).toFloat()
        val hasMask = enc.inputIds.any { it == ProofreadTokenizer.MASK_ID }
        if (winProb < thresholds.windowGateProbThresh && !hasMask) {
            return Triple(enc.inputIds.copyOf(), IntArray(l), IntArray(l))
        }

        val predMlm = enc.inputIds.copyOf()
        val predBio = IntArray(l)
        val predBnd = IntArray(l)
        val bioProbsRow = FloatArray(NUM_BIO_CLASSES)
        val bndProbsRow = FloatArray(NUM_BND_CLASSES)

        for (idx in 1 until maxOf(1, l - 1)) {
            val tid = enc.inputIds[idx]
            if (tid == ProofreadTokenizer.CLS_ID ||
                tid == ProofreadTokenizer.SEP_ID ||
                tid == ProofreadTokenizer.PAD_ID
            ) {
                continue
            }
            val locked = enc.entityLockMask[idx] == 1
            val innerLocked = enc.entityLockInnerMask[idx] == 1

            // Struct argmax
            val stBase = idx * NUM_STRUCT_CLASSES
            var predStruct = 0
            var bestStVal = structLogits[stBase]
            for (c in 1 until NUM_STRUCT_CLASSES) {
                if (structLogits[stBase + c] > bestStVal) {
                    bestStVal = structLogits[stBase + c]
                    predStruct = c
                }
            }

            // 1. BIO
            softmaxRow(bioLogits, idx * NUM_BIO_CLASSES, NUM_BIO_CLASSES, bioProbsRow)
            var bestBio = 0
            var bestBioVal = bioProbsRow[0]
            var maxBioEdit = 0f
            for (c in 1 until NUM_BIO_CLASSES) {
                val p = bioProbsRow[c]
                if (p > bestBioVal) {
                    bestBioVal = p
                    bestBio = c
                }
                if (p > maxBioEdit) maxBioEdit = p
            }
            if (!locked && bestBio != 0 && maxBioEdit >= thresholds.bioEditProbThresh) {
                predBio[idx] = bestBio
                continue
            }

            // 2. Boundary
            softmaxRow(bndLogits, idx * NUM_BND_CLASSES, NUM_BND_CLASSES, bndProbsRow)
            if (tid == ProofreadTokenizer.NL_ID) {
                if (!locked && predStruct == 0 &&
                    bndProbsRow[ProofreadTokenizer.BND_MERGE_NL_BREAK] >= thresholds.boundaryEditProbThresh
                ) {
                    predBnd[idx] = ProofreadTokenizer.BND_MERGE_NL_BREAK
                }
                continue
            }

            if (!innerLocked) {
                bndProbsRow[ProofreadTokenizer.BND_MERGE_NL_BREAK] = 0f
                if (predStruct != 0) {
                    bndProbsRow[ProofreadTokenizer.BND_INSERT_NL] = 0f
                    bndProbsRow[ProofreadTokenizer.BND_INSERT_PERIOD] = 0f
                    bndProbsRow[ProofreadTokenizer.BND_INSERT_PERIOD_NL] = 0f
                    bndProbsRow[ProofreadTokenizer.BND_INSERT_CLOSE_QUOTE_NL] = 0f
                }
                var bestBn = 0
                var bestBnVal = bndProbsRow[0]
                var maxBnEdit = 0f
                for (c in 1 until NUM_BND_CLASSES) {
                    val p = bndProbsRow[c]
                    if (p > bestBnVal) {
                        bestBnVal = p
                        bestBn = c
                    }
                    if (p > maxBnEdit) maxBnEdit = p
                }
                if (bestBn != 0 && maxBnEdit >= thresholds.boundaryEditProbThresh) {
                    predBnd[idx] = bestBn
                }
            }

            // 3. Constrained MLM
            if (!locked) {
                val rowCands = enc.candidateIds[idx]
                val candBase = idx * k
                var hasC = false
                var bestCid = tid
                var bestCLogit = -1e9f
                for (j in 0 until k) {
                    val cid = rowCands[j]
                    if (cid >= 0) {
                        hasC = true
                        val sc = candMlm[candBase + j]
                        if (sc > bestCLogit) {
                            bestCLogit = sc
                            bestCid = cid
                        }
                    }
                }
                if (tid == ProofreadTokenizer.MASK_ID) {
                    predMlm[idx] = if (hasC) bestCid else fullTop1[idx].toInt()
                } else {
                    val reqMargin = thresholds.charEditMargin +
                        (if (enc.clueTypeIds[idx] == 0) thresholds.plainCharExtraMargin else 0f)
                    if (hasC && bestCid != tid && (bestCLogit - origMlm[idx]) >= reqMargin) {
                        predMlm[idx] = bestCid
                    }
                }
            }
        }
        return Triple(predMlm, predBio, predBnd)
    }

    private fun softmaxRow(src: FloatArray, offset: Int, len: Int, dst: FloatArray) {
        var maxV = src[offset]
        for (i in 1 until len) {
            if (src[offset + i] > maxV) maxV = src[offset + i]
        }
        var sum = 0.0
        for (i in 0 until len) {
            val e = exp((src[offset + i] - maxV).toDouble())
            dst[i] = e.toFloat()
            sum += e
        }
        val inv = (1.0 / sum).toFloat()
        for (i in 0 until len) {
            dst[i] *= inv
        }
    }

    private fun readFloatTensor(result: OrtSession.Result, name: String, expectedElements: Int): FloatArray {
        val tensor = result.get(name).orElseThrow { IllegalStateException("Missing ONNX output '$name'") } as OnnxTensor
        val buf = tensor.floatBuffer
        check(buf.remaining() == expectedElements) {
            "Unexpected float element count for '$name': expected $expectedElements, got ${buf.remaining()}"
        }
        val out = FloatArray(expectedElements)
        buf.get(out)
        return out
    }

    private fun readLongTensor(result: OrtSession.Result, name: String, expectedElements: Int): LongArray {
        val tensor = result.get(name).orElseThrow { IllegalStateException("Missing ONNX output '$name'") } as OnnxTensor
        val buf = tensor.longBuffer
        check(buf.remaining() == expectedElements) {
            "Unexpected long element count for '$name': expected $expectedElements, got ${buf.remaining()}"
        }
        val out = LongArray(expectedElements)
        buf.get(out)
        return out
    }

    private data class ChapterWindowSegment(
        val body: String,
        val trailingSeparator: String
    )

    companion object {
        const val IN_INPUT_IDS = "input_ids"
        const val IN_ATTENTION_MASK = "attention_mask"
        const val IN_CLUE_TYPE_IDS = "clue_type_ids"
        const val IN_CANDIDATE_IDS = "candidate_ids"

        const val OUT_CAND_MLM_LOGITS = "cand_mlm_logits"
        const val OUT_ORIG_MLM_LOGIT = "orig_mlm_logit"
        const val OUT_FULL_MASK_TOP1_ID = "full_mask_top1_id"
        const val OUT_BIO_LOGITS = "bio_logits"
        const val OUT_BOUNDARY_LOGITS = "boundary_logits"
        const val OUT_STRUCT_LOGITS = "struct_logits"
        const val OUT_NEEDS_EDIT_LOGIT = "needs_edit_logit"

        const val NUM_BIO_CLASSES = 5
        const val NUM_BND_CLASSES = 7
        const val NUM_STRUCT_CLASSES = 4

        val REQUIRED_INPUTS = setOf(IN_INPUT_IDS, IN_ATTENTION_MASK, IN_CLUE_TYPE_IDS, IN_CANDIDATE_IDS)
        val REQUIRED_OUTPUTS = setOf(
            OUT_CAND_MLM_LOGITS,
            OUT_ORIG_MLM_LOGIT,
            OUT_FULL_MASK_TOP1_ID,
            OUT_BIO_LOGITS,
            OUT_BOUNDARY_LOGITS,
            OUT_STRUCT_LOGITS,
            OUT_NEEDS_EDIT_LOGIT
        )

        private fun sliceLosslessChapterWindows(
            text: String,
            targetChars: Int = 320,
            maxChars: Int = 410
        ): List<ChapterWindowSegment> {
            if (text.isEmpty()) return emptyList()
            // Split into (lineContent, newlineRun) pairs so concatenation is 100% lossless on zero-edit chapters.
            val lines = ArrayList<ChapterWindowSegment>()
            var i = 0
            val n = text.length
            while (i < n) {
                var lineEnd = i
                while (lineEnd < n && text[lineEnd] != '\n') lineEnd += 1
                var sepEnd = lineEnd
                while (sepEnd < n && text[sepEnd] == '\n') sepEnd += 1
                val body = text.substring(i, lineEnd)
                val sep = text.substring(lineEnd, sepEnd)
                if (body.length <= maxChars) {
                    lines.add(ChapterWindowSegment(body, sep))
                } else {
                    // Split >410-char mega-paragraph at sentence boundaries while keeping exact characters.
                    var cur = 0
                    while (cur < body.length) {
                        var end = minOf(body.length, cur + maxChars)
                        if (end < body.length) {
                            var splitAt = -1
                            for (p in (end - 1) downTo maxOf(cur + 80, end - 140)) {
                                if (body[p] in "。！？…”") {
                                    splitAt = p + 1
                                    break
                                }
                            }
                            if (splitAt > cur) end = splitAt
                        }
                        val subSep = if (end == body.length) sep else ""
                        lines.add(ChapterWindowSegment(body.substring(cur, end), subSep))
                        cur = end
                    }
                }
                i = sepEnd
            }

            val windows = ArrayList<ChapterWindowSegment>()
            val curBody = StringBuilder()
            var pendingSep = ""
            for (seg in lines) {
                val candLen = if (curBody.isEmpty()) seg.body.length else curBody.length + pendingSep.length + seg.body.length
                if (curBody.isNotEmpty() && (candLen > targetChars || seg.body.length >= 260)) {
                    windows.add(ChapterWindowSegment(curBody.toString(), pendingSep))
                    curBody.setLength(0)
                    pendingSep = ""
                }
                if (curBody.isNotEmpty()) {
                    curBody.append(pendingSep)
                }
                curBody.append(seg.body)
                pendingSep = seg.trailingSeparator
            }
            if (curBody.isNotEmpty() || pendingSep.isNotEmpty()) {
                windows.add(ChapterWindowSegment(curBody.toString(), pendingSep))
            }
            return windows
        }

        private fun loadConfusionTables(
            file: File,
            tokenizer: ProofreadTokenizer,
            maxCandidates: Int
        ): Pair<Map<String, IntArray>, Map<Char, IntArray>> {
            val root = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
            val pyObj = root.getAsJsonObject("pinyin_syllable_candidates")
            val pyMap = HashMap<String, IntArray>(pyObj?.size() ?: 0)
            pyObj?.entrySet()?.forEach { (key, elem) ->
                val chars = elem.asString
                val ids = ArrayList<Int>(minOf(maxCandidates, chars.length))
                for (ch in chars) {
                    if (ids.size >= maxCandidates) break
                    val tid = tokenizer.tokenToId(ch.toString())
                    if (tid != null) ids.add(tid)
                }
                if (ids.isNotEmpty()) pyMap[key] = ids.toIntArray()
            }

            val cfObj = root.getAsJsonObject("char_confusion_map")
            val cfMap = HashMap<Char, IntArray>(cfObj?.size() ?: 0)
            cfObj?.entrySet()?.forEach { (key, elem) ->
                if (key.length == 1) {
                    val srcCh = key[0]
                    val srcTid = tokenizer.tokenToId(key)
                    val ids = ArrayList<Int>(maxCandidates)
                    if (elem.isJsonArray) {
                        for (item in elem.asJsonArray) {
                            if (ids.size >= maxCandidates - 1) break
                            val s = item.asString
                            val tid = tokenizer.tokenToId(s)
                            if (tid != null && tid != srcTid) ids.add(tid)
                        }
                    } else {
                        for (ch in elem.asString) {
                            if (ids.size >= maxCandidates - 1) break
                            val tid = tokenizer.tokenToId(ch.toString())
                            if (tid != null && tid != srcTid) ids.add(tid)
                        }
                    }
                    if (ids.isNotEmpty()) cfMap[srcCh] = ids.toIntArray()
                }
            }
            return pyMap to cfMap
        }
    }
}
