package com.ldp.reader.sourceengine.content.proofread

import java.io.File
import java.util.Locale

internal data class FoldedTokenSlot(
    val tokenStr: String,
    val tokenId: Int,
    val normStart: Int,
    val normEnd: Int,
    val origStart: Int,
    val origEnd: Int,
    val clueTypeId: Int = 0,
    val candidateIds: IntArray = EMPTY_INTS,
    val isFoldedMask: Boolean = false
) {
    companion object {
        private val EMPTY_INTS = IntArray(0)
    }
}

internal data class FoldedProofreadEncoding(
    val originalText: String,
    val normalizedText: String,
    val inputIds: IntArray,
    val clueTypeIds: IntArray,
    val entityLockMask: IntArray,
    val entityLockInnerMask: IntArray,
    val candidateIds: Array<IntArray>,
    val slots: List<FoldedTokenSlot>
)

/**
 * Pure-Kotlin 12,000-vocab `ProofreadTokenizer` & BIO/Boundary coherence post-processor
 * matching `ml/model/proofread_tokenizer.py` (`NovelProofread-6L` v6.10).
 */
class ProofreadTokenizer(
    vocabLines: List<String>,
    private val doLowerCase: Boolean = true,
    private val maxInputCharsPerWord: Int = 100
) {
    private val idToToken: Array<String>
    private val vocab: Map<String, Int>

    init {
        val cleaned = vocabLines
            .map { it.trimEnd('\r', '\n') }
            .dropLastWhile { it.isEmpty() }
        require(cleaned.size == EXPECTED_VOCAB_SIZE) {
            "Expected $EXPECTED_VOCAB_SIZE tokens in vocab.txt, got ${cleaned.size}"
        }
        val tokens = cleaned.toTypedArray()
        val map = HashMap<String, Int>(tokens.size * 2)
        tokens.forEachIndexed { idx, tok -> map[tok] = idx }

        BASE_V9_SPECIAL_TOKENS.forEach { (tok, idx) ->
            map.remove(tokens[idx])
            tokens[idx] = tok
            map[tok] = idx
        }
        ProofreadCharNormalizer.PROOFREAD_SPECIAL_SLOT_PLAN.forEach { (tok, idx) ->
            val prev = tokens[idx]
            if (prev != tok) map.remove(prev)
            tokens[idx] = tok
            map[tok] = idx
        }
        idToToken = tokens
        vocab = map
    }

    val vocabSize: Int
        get() = idToToken.size

    fun tokenToId(token: String): Int? = vocab[token]

    fun idToTokenStr(id: Int): String = if (id in idToToken.indices) idToToken[id] else "[UNK]"

    internal fun tokenizeWithOffsets(text: String): List<Triple<String, Int, Int>> {
        if (text.isEmpty()) return emptyList()
        val result = ArrayList<Triple<String, Int, Int>>(text.length)
        val n = text.length
        var i = 0
        while (i < n) {
            val ch = text[i]
            val cp = ch.code
            if (ch == '\n') {
                result.add(Triple(NL_TOKEN, i, i + 1))
                i += 1
                continue
            }
            if (ch == '\r') {
                val step = if (i + 1 < n && text[i + 1] == '\n') 2 else 1
                result.add(Triple(NL_TOKEN, i, i + step))
                i += step
                continue
            }
            if (Character.isHighSurrogate(ch) && i + 1 < n && Character.isLowSurrogate(text[i + 1])) {
                val fullCp = Character.toCodePoint(ch, text[i + 1])
                if (isChineseCodePoint(fullCp)) {
                    val s = text.substring(i, i + 2)
                    val tok = if (vocab.containsKey(s)) s else "[UNK]"
                    result.add(Triple(tok, i, i + 2))
                }
                i += 2
                continue
            }
            if (cp == 0 || cp == 0xFFFD || isControlChar(ch)) {
                i += 1
                continue
            }
            if (ch == ' ' || ch == '\t' || isUnicodeSpaceSeparator(ch)) {
                i += 1
                continue
            }
            if (isChineseCodePoint(cp) || ch in SINGLE_CHAR_EXTRA_VOCAB || isPunctuationChar(ch)) {
                val rawLow = if (doLowerCase) ch.toString().lowercase(Locale.ROOT) else ch.toString()
                val lowCh = if (rawLow.length == 1) rawLow else ch.toString()
                val tok = when {
                    vocab.containsKey(lowCh) -> lowCh
                    vocab.containsKey(ch.toString()) -> ch.toString()
                    else -> "[UNK]"
                }
                result.add(Triple(tok, i, i + 1))
                i += 1
                continue
            }

            var j = i
            val bufChars = StringBuilder()
            val bufOs = ArrayList<Int>()
            val bufOe = ArrayList<Int>()
            while (j < n) {
                val cj = text[j]
                val cpj = cj.code
                if (cj == '\n' || cj == '\r' || cj == ' ' || cj == '\t' ||
                    cpj == 0 || cpj == 0xFFFD || isControlChar(cj) || isUnicodeSpaceSeparator(cj) ||
                    isChineseCodePoint(cpj) || cj in SINGLE_CHAR_EXTRA_VOCAB || isPunctuationChar(cj) ||
                    Character.isHighSurrogate(cj)
                ) {
                    break
                }
                val rawLowJ = if (doLowerCase) cj.toString().lowercase(Locale.ROOT) else cj.toString()
                bufChars.append(rawLowJ[0])
                bufOs.add(j)
                bufOe.add(j + 1)
                j += 1
            }
            if (bufChars.isNotEmpty()) {
                result.addAll(wordpieceWithOffsets(bufChars.toString(), i, bufOs, bufOe))
            }
            i = j
        }
        return result
    }

    internal fun encodeFoldedWindow(
        rawText: String,
        pinyinCandidatesMap: Map<String, IntArray>,
        charConfusionMap: Map<Char, IntArray>,
        entityLockOrigSpans: List<Pair<Int, Int>> = emptyList(),
        maxCandidates: Int = DEFAULT_MAX_CANDIDATES,
        maxSeqLen: Int = DEFAULT_MAX_SEQ_LEN
    ): FoldedProofreadEncoding {
        val view = ProofreadCharNormalizer.normalizeWithOffsets(rawText)
        val normText = view.normalizedText

        val activeClues = ArrayList<DetectedClueSpan>()
        var lastEnd = 0
        for (cl in view.clueSpans) {
            if (cl.kind !in FOLDABLE_KINDS) continue
            if (cl.normStart < lastEnd) continue
            activeClues.add(cl)
            lastEnd = cl.normEnd
        }

        val tradNormPositions = HashSet<Int>()
        val censorBoxPositions = HashSet<Int>()
        for (cl in view.clueSpans) {
            if (cl.kind == "trad_norm") {
                tradNormPositions.add(cl.normStart)
            } else if (cl.kind == "censor_box") {
                for (p in cl.normStart until cl.normEnd) censorBoxPositions.add(p)
            }
        }

        val slots = ArrayList<FoldedTokenSlot>(minOf(maxSeqLen, normText.length + 4))
        slots.add(FoldedTokenSlot("[CLS]", CLS_ID, 0, 0, 0, 0, clueTypeId = 0))

        fun tokenizePlainSegment(segNs: Int, segNe: Int) {
            if (segNe <= segNs) return
            val sub = normText.substring(segNs, segNe)
            for ((tokStr, relS, relE) in tokenizeWithOffsets(sub)) {
                val ns = segNs + relS
                val ne = segNs + relE
                val (os, oe) = view.mapNormSpanToOrig(ns, ne)
                val tid = vocab[tokStr] ?: UNK_ID
                val cType = when {
                    ns in censorBoxPositions -> CLUE_GBK_OR_CENSOR_HOLE
                    ns in tradNormPositions -> CLUE_TRAD_VARIANT
                    else -> CLUE_NONE
                }
                val cands = if (tokStr.length == 1) {
                    val ch = tokStr[0]
                    val confIds = charConfusionMap[ch]
                    val punctChars = HALFWIDTH_PUNCT_CANDS[ch]
                    when {
                        confIds != null -> buildLeadingOrigCandidates(tid, confIds, maxCandidates)
                        punctChars != null -> {
                            val pIds = punctChars.mapNotNull { vocab[it] }.toIntArray()
                            buildLeadingOrigCandidates(tid, pIds, maxCandidates)
                        }
                        else -> EMPTY_INTS
                    }
                } else {
                    EMPTY_INTS
                }
                slots.add(
                    FoldedTokenSlot(
                        tokenStr = tokStr,
                        tokenId = tid,
                        normStart = ns,
                        normEnd = ne,
                        origStart = os,
                        origEnd = oe,
                        clueTypeId = cType,
                        candidateIds = cands,
                        isFoldedMask = false
                    )
                )
            }
        }

        var cursor = 0
        for (cl in activeClues) {
            if (cl.normStart > cursor) {
                tokenizePlainSegment(cursor, cl.normStart)
            }
            when (cl.kind) {
                "tone_pinyin", "toneless_pinyin" -> {
                    val syls = cl.syllables.ifEmpty { listOf(cl.cluePayload to 0) }
                    syls.forEachIndexed { sIdx, (baseSyl, tone) ->
                        val os = if (sIdx == 0) cl.origStart else cl.origEnd
                        val oe = cl.origEnd
                        val cType = when (tone) {
                            1 -> CLUE_TONE_1
                            2 -> CLUE_TONE_2
                            3 -> CLUE_TONE_3
                            4 -> CLUE_TONE_4
                            else -> CLUE_TONELESS_PINYIN
                        }
                        val rawCands = pinyinCandidatesMap["$baseSyl$tone"]
                            ?.takeIf { it.isNotEmpty() }
                            ?: pinyinCandidatesMap[baseSyl]
                            ?: EMPTY_INTS
                        val cands = if (rawCands.size > maxCandidates) rawCands.copyOf(maxCandidates) else rawCands
                        slots.add(
                            FoldedTokenSlot(
                                tokenStr = "[MASK]",
                                tokenId = MASK_ID,
                                normStart = if (sIdx == 0) cl.normStart else cl.normEnd,
                                normEnd = cl.normEnd,
                                origStart = os,
                                origEnd = oe,
                                clueTypeId = cType,
                                candidateIds = cands,
                                isFoldedMask = true
                            )
                        )
                    }
                }
                "split_radical" -> {
                    val tgtId = vocab[cl.cluePayload]
                    val cands = if (tgtId != null) intArrayOf(tgtId) else EMPTY_INTS
                    slots.add(
                        FoldedTokenSlot(
                            tokenStr = "[MASK]",
                            tokenId = MASK_ID,
                            normStart = cl.normStart,
                            normEnd = cl.normEnd,
                            origStart = cl.origStart,
                            origEnd = cl.origEnd,
                            clueTypeId = CLUE_SPLIT_RADICAL,
                            candidateIds = cands,
                            isFoldedMask = true
                        )
                    )
                }
                "star_interrupted" -> {
                    val sepTok = if (cl.normEnd > cl.normStart) normText[cl.normStart].toString() else "*"
                    val sepTid = vocab[sepTok] ?: UNK_ID
                    slots.add(
                        FoldedTokenSlot(
                            tokenStr = sepTok,
                            tokenId = sepTid,
                            normStart = cl.normStart,
                            normEnd = cl.normEnd,
                            origStart = cl.origStart,
                            origEnd = cl.origEnd,
                            clueTypeId = CLUE_STAR_STRIPPED,
                            candidateIds = EMPTY_INTS,
                            isFoldedMask = false
                        )
                    )
                }
                "foreign_name_dot_qmark" -> {
                    val sepTok = if (cl.normEnd > cl.normStart) normText[cl.normStart].toString() else "?"
                    val sepTid = vocab[sepTok] ?: UNK_ID
                    val cands = if (sepTid != MIDDLE_DOT_ID) intArrayOf(sepTid, MIDDLE_DOT_ID) else intArrayOf(MIDDLE_DOT_ID)
                    slots.add(
                        FoldedTokenSlot(
                            tokenStr = sepTok,
                            tokenId = sepTid,
                            normStart = cl.normStart,
                            normEnd = cl.normEnd,
                            origStart = cl.origStart,
                            origEnd = cl.origEnd,
                            clueTypeId = CLUE_GBK_OR_CENSOR_HOLE,
                            candidateIds = cands,
                            isFoldedMask = false
                        )
                    )
                }
                "gbk_qmark" -> {
                    slots.add(
                        FoldedTokenSlot(
                            tokenStr = "[MASK]",
                            tokenId = MASK_ID,
                            normStart = cl.normStart,
                            normEnd = cl.normEnd,
                            origStart = cl.origStart,
                            origEnd = cl.origEnd,
                            clueTypeId = CLUE_GBK_OR_CENSOR_HOLE,
                            candidateIds = EMPTY_INTS,
                            isFoldedMask = true
                        )
                    )
                }
            }
            cursor = cl.normEnd
        }

        if (cursor < normText.length) {
            tokenizePlainSegment(cursor, normText.length)
        }

        if (slots.size > maxSeqLen - 1) {
            var cut = maxSeqLen - 1
            while (cut > 1 && slots[cut].isFoldedMask && slots[cut].origEnd == slots[cut].origStart) {
                cut -= 1
            }
            if (cut < maxSeqLen - 1 && cut > 1 && slots[cut - 1].isFoldedMask &&
                slots[cut].origEnd == slots[cut - 1].origEnd
            ) {
                cut -= 1
            }
            val keepCount = maxOf(1, cut)
            while (slots.size > keepCount) {
                slots.removeAt(slots.lastIndex)
            }
        }
        slots.add(
            FoldedTokenSlot(
                tokenStr = "[SEP]",
                tokenId = SEP_ID,
                normStart = normText.length,
                normEnd = normText.length,
                origStart = rawText.length,
                origEnd = rawText.length,
                clueTypeId = 0
            )
        )

        val seqLen = slots.size
        val inputIds = IntArray(seqLen)
        val clueTypeIds = IntArray(seqLen)
        val entityLockMask = IntArray(seqLen)
        val entityLockInnerMask = IntArray(seqLen)
        val candidateMatrix = Array(seqLen) { IntArray(maxCandidates) { -1 } }

        var prevLocked = 0
        var prevInnerLocked = 0
        slots.forEachIndexed { idx, sl ->
            inputIds[idx] = sl.tokenId
            clueTypeIds[idx] = sl.clueTypeId
            var locked = 0
            var innerLocked = 0
            if (sl.origEnd > sl.origStart) {
                for ((ls, le) in entityLockOrigSpans) {
                    if (sl.origStart < le && sl.origEnd > ls) {
                        locked = 1
                        if (sl.origEnd < le) innerLocked = 1
                    }
                }
            } else if (sl.isFoldedMask && sl.origStart == sl.origEnd) {
                locked = prevLocked
                innerLocked = prevInnerLocked
            }
            prevLocked = locked
            prevInnerLocked = innerLocked
            entityLockMask[idx] = locked
            entityLockInnerMask[idx] = innerLocked

            val cLen = minOf(maxCandidates, sl.candidateIds.size)
            for (k in 0 until cLen) {
                candidateMatrix[idx][k] = sl.candidateIds[k]
            }
        }

        return FoldedProofreadEncoding(
            originalText = rawText,
            normalizedText = normText,
            inputIds = inputIds,
            clueTypeIds = clueTypeIds,
            entityLockMask = entityLockMask,
            entityLockInnerMask = entityLockInnerMask,
            candidateIds = candidateMatrix,
            slots = slots
        )
    }

    internal fun applyPredictionsToRawText(
        enc: FoldedProofreadEncoding,
        rawPredMlmIds: IntArray,
        rawPredBioIds: IntArray,
        rawPredBoundaryIds: IntArray,
        explicitTradWriteback: Boolean = false
    ): String {
        val l = enc.slots.size
        val raw = enc.originalText
        if (l <= 2 || raw.isEmpty()) return raw

        var hasAnyAction = false
        for (idx in 1 until (l - 1)) {
            val sl = enc.slots[idx]
            if (rawPredMlmIds[idx] != sl.tokenId ||
                rawPredBioIds[idx] != 0 ||
                rawPredBoundaryIds[idx] != 0 ||
                (explicitTradWriteback && sl.clueTypeId == CLUE_TRAD_VARIANT &&
                    raw.substring(sl.origStart, sl.origEnd) != sl.tokenStr)
            ) {
                hasAnyAction = true
                break
            }
        }
        if (!hasAnyAction) return raw

        val (predMlmIds, predBioIds, predBoundaryIds) = cohereAndGuardSlotPredictions(
            enc, rawPredMlmIds, rawPredBioIds, rawPredBoundaryIds
        )

        val patchesBySpan = LinkedHashMap<Pair<Int, Int>, MutableList<String>>()
        val spanOrder = ArrayList<Pair<Int, Int>>()
        var activeGroupSpan: Pair<Int, Int>? = null
        var activeGroupHasRealFill = false
        var activeGroupRawOrig = ""
        var activeBioDelSpan: Pair<Int, Int>? = null

        fun flushBioDelSpan() {
            val del = activeBioDelSpan ?: return
            var ds = del.first
            var de = del.second
            while (ds > 0 && raw[ds - 1] in INVISIBLE_SKIP_CHARS) ds -= 1
            while (de < raw.length && raw[de] in INVISIBLE_SKIP_CHARS) de += 1
            val sub = raw.substring(ds, de)
            if ((ds == 0 || raw[ds - 1] == '\n') && de < raw.length && raw[de] == '\n' && sub.endsWith('\n')) {
                // Keep trailing newline intact
            } else if (ds > 0 && raw[ds - 1] == '\n' && (de == raw.length || raw[de] == '\n') && !sub.contains('\n')) {
                ds -= 1
            } else if (ds == 0 && de < raw.length && raw[de] == '\n' && !sub.contains('\n')) {
                de += 1
            }
            val spDel = ds to de
            if (!patchesBySpan.containsKey(spDel)) spanOrder.add(spDel)
            patchesBySpan[spDel] = mutableListOf("")
            activeBioDelSpan = null
        }

        for (idx in 1 until (l - 1)) {
            val sl = enc.slots[idx]
            val locked = enc.entityLockMask[idx] == 1
            val innerLocked = enc.entityLockInnerMask[idx] == 1
            val bioId = predBioIds[idx]
            val bndId = predBoundaryIds[idx]
            val predTid = predMlmIds[idx]

            val nextIsSameFolded = (idx + 1 < l - 1) &&
                enc.slots[idx + 1].isFoldedMask &&
                enc.slots[idx + 1].origEnd == sl.origEnd &&
                sl.isFoldedMask

            // 1. BIO Ad / Inline-Watermark / Star-Separator / Author-PS deletion
            if (!locked && bioId in 1..4) {
                if (sl.origEnd > sl.origStart) {
                    val cur = activeBioDelSpan
                    activeBioDelSpan = if (cur == null) {
                        sl.origStart to sl.origEnd
                    } else {
                        minOf(cur.first, sl.origStart) to maxOf(cur.second, sl.origEnd)
                    }
                }
                activeGroupSpan = null
                activeGroupHasRealFill = false
                continue
            }
            flushBioDelSpan()

            // 2. Explicit [NL] token
            if (sl.tokenId == NL_ID) {
                activeGroupSpan = null
                activeGroupHasRealFill = false
                if (!locked && bndId == BND_MERGE_NL_BREAK && sl.origEnd > sl.origStart) {
                    val sp = sl.origStart to sl.origEnd
                    if (!patchesBySpan.containsKey(sp)) spanOrder.add(sp)
                    patchesBySpan[sp] = mutableListOf("")
                }
                continue
            }

            // 3. Base surface character(s)
            var predTokStr = if (predTid in idToToken.indices) idToToken[predTid] else sl.tokenStr
            if (predTokStr.startsWith("##")) predTokStr = predTokStr.substring(2)

            val surface: String?
            if (locked && !sl.isFoldedMask) {
                surface = raw.substring(sl.origStart, sl.origEnd)
                activeGroupSpan = null
                activeGroupHasRealFill = false
            } else if (sl.isFoldedMask) {
                val isBlocked = locked || predTid == MASK_ID || predTid == UNK_ID || predTid == PAD_ID ||
                    predTokStr.startsWith('[')
                val chosenCh = if (isBlocked) "" else predTokStr
                val isRealFill = !isBlocked
                if (sl.origEnd > sl.origStart) {
                    val grp = sl.origStart to sl.origEnd
                    activeGroupSpan = grp
                    activeGroupRawOrig = raw.substring(sl.origStart, sl.origEnd)
                    activeGroupHasRealFill = isRealFill
                    if (!patchesBySpan.containsKey(grp)) spanOrder.add(grp)
                    patchesBySpan[grp] = mutableListOf(chosenCh)
                } else if (activeGroupSpan != null && sl.origEnd == activeGroupSpan.second) {
                    if (isRealFill) activeGroupHasRealFill = true
                    patchesBySpan[activeGroupSpan]?.add(chosenCh)
                }
                if (!nextIsSameFolded && activeGroupSpan != null && !activeGroupHasRealFill) {
                    patchesBySpan[activeGroupSpan] = mutableListOf(activeGroupRawOrig)
                }
                surface = null
            } else {
                activeGroupSpan = null
                activeGroupHasRealFill = false
                val origSub = raw.substring(sl.origStart, sl.origEnd)
                surface = when {
                    predTid != sl.tokenId && !predTokStr.startsWith('[') && sl.origEnd > sl.origStart -> predTokStr
                    explicitTradWriteback && sl.clueTypeId == CLUE_TRAD_VARIANT &&
                        predTid == sl.tokenId && !sl.tokenStr.startsWith('[') && sl.origEnd > sl.origStart -> sl.tokenStr
                    else -> origSub
                }
            }

            // 4. Boundary edit suffix
            val suffix = if (!innerLocked && !nextIsSameFolded) {
                when (bndId) {
                    BND_INSERT_NL -> "\n"
                    BND_INSERT_PERIOD -> "。"
                    BND_INSERT_PERIOD_NL -> "。\n"
                    BND_INSERT_CLOSE_QUOTE -> "”"
                    BND_INSERT_CLOSE_QUOTE_NL -> "”\n"
                    else -> ""
                }
            } else {
                ""
            }

            if (surface != null) {
                val newVal = surface + suffix
                val origSub = raw.substring(sl.origStart, sl.origEnd)
                if (newVal != origSub && sl.origEnd >= sl.origStart) {
                    val sp = sl.origStart to sl.origEnd
                    if (!patchesBySpan.containsKey(sp)) spanOrder.add(sp)
                    patchesBySpan[sp] = mutableListOf(newVal)
                }
            } else if (suffix.isNotEmpty() && activeGroupSpan != null) {
                patchesBySpan[activeGroupSpan]?.add(suffix)
            }
        }

        flushBioDelSpan()
        if (spanOrder.isEmpty()) return raw

        val finalPatches = ArrayList<Triple<Int, Int, String>>()
        var lastE = -1
        for (sp in spanOrder.sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })) {
            val (s, e) = sp
            if (s < lastE) continue
            val repl = patchesBySpan[sp]?.joinToString("").orEmpty()
            if (raw.substring(s, e) != repl) {
                finalPatches.add(Triple(s, e, repl))
            }
            lastE = e
        }
        return if (finalPatches.isEmpty()) raw else ProofreadCharNormalizer.applyPatchOverlay(raw, finalPatches)
    }

    internal fun cohereAndGuardSlotPredictions(
        enc: FoldedProofreadEncoding,
        rawPredMlm: IntArray,
        rawPredBio: IntArray,
        rawPredBnd: IntArray
    ): Triple<IntArray, IntArray, IntArray> {
        val l = enc.slots.size
        val raw = enc.originalText
        val n = raw.length
        val pm = rawPredMlm.copyOf(l)
        val pb = rawPredBio.copyOf(l)
        val pbn = rawPredBnd.copyOf(l)
        if (n == 0 || l <= 2) return Triple(pm, pb, pbn)

        val lockedChar = BooleanArray(n)
        for (idx in 1 until (l - 1)) {
            val sl = enc.slots[idx]
            if (enc.entityLockMask[idx] == 1 && sl.origEnd > sl.origStart) {
                for (pos in maxOf(0, sl.origStart) until minOf(n, sl.origEnd)) {
                    lockedChar[pos] = true
                }
            }
        }

        val lineSpans = ArrayList<Pair<Int, Int>>()
        var curS = 0
        for (part in raw.split('\n')) {
            val curE = curS + part.length
            lineSpans.add(curS to curE)
            curS = curE + 1
        }

        fun findLineIdx(charPos: Int): Int {
            var lo = 0
            var hi = lineSpans.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val (ls, le) = lineSpans[mid]
                if (charPos < ls) hi = mid - 1
                else if (charPos > le) lo = mid + 1
                else return mid
            }
            return lo.coerceIn(0, lineSpans.lastIndex)
        }

        // 1. BIO Span Coherence & Atomic Closure
        val hasNonStarBio = (1 until (l - 1)).any { idx ->
            pb[idx] != 0 && enc.slots[idx].clueTypeId != CLUE_STAR_STRIPPED
        }
        if (hasNonStarBio) {
            val charBio = IntArray(n)
            for (idx in 1 until (l - 1)) {
                val sl = enc.slots[idx]
                if (pb[idx] != 0 && sl.clueTypeId != CLUE_STAR_STRIPPED && enc.entityLockMask[idx] == 0) {
                    for (pos in maxOf(0, sl.origStart) until minOf(n, sl.origEnd)) {
                        if (!lockedChar[pos] && raw[pos] != '\n') {
                            charBio[pos] = pb[idx]
                        }
                    }
                }
            }

            // (a) Same-line balanced brackets
            for ((ls, le) in lineSpans) {
                val stack = ArrayDeque<Pair<Char, Int>>()
                for (pos in ls until le) {
                    val ch = raw[pos]
                    val expectedClose = OPEN_TO_CLOSE_BRACKETS[ch]
                    if (expectedClose != null) {
                        stack.addLast(expectedClose to pos)
                    } else if (stack.isNotEmpty() && ch == stack.last().first) {
                        val (_, bs) = stack.removeLast()
                        val be = pos + 1
                        val spanLen = be - bs
                        if (spanLen in 3..110 && !(bs until be).any { lockedChar[it] }) {
                            val fired = (bs until be).map { charBio[it] }.filter { it != 0 }
                            if (fired.isNotEmpty()) {
                                val ratio = fired.size.toFloat() / spanLen.toFloat()
                                val hasCue = BRACKET_AD_PS_CUE_RE.containsMatchIn(raw.substring(bs, be))
                                val fill = if ((hasCue && fired.size >= 2) || ratio >= 0.48f) fired[0] else 0
                                for (k in bs until be) charBio[k] = fill
                            }
                        }
                    }
                }
            }

            // (b) Contiguous ASCII domain/URL token closure
            for (m in ASCII_DOMAIN_TOKEN_RE.findAll(raw)) {
                val us = m.range.first
                val ue = m.range.last + 1
                if (!(us until ue).any { lockedChar[it] }) {
                    val fired = (us until ue).map { charBio[it] }.filter { it != 0 }
                    if (fired.isNotEmpty()) {
                        val fill = if (fired.size.toFloat() / (ue - us).toFloat() >= 0.30f) fired[0] else 0
                        for (k in us until ue) charBio[k] = fill
                    }
                }
            }

            // (c) Bridge <=4 char gaps on the same line
            for ((ls, le) in lineSpans) {
                var pos = ls
                while (pos < le) {
                    if (charBio[pos] != 0) {
                        var rEnd = pos + 1
                        while (rEnd < le && charBio[rEnd] != 0) rEnd += 1
                        var gapEnd = rEnd
                        while (gapEnd < le && charBio[gapEnd] == 0 && (gapEnd - rEnd) <= 4) gapEnd += 1
                        if (gapEnd < le && charBio[gapEnd] != 0 && (gapEnd - rEnd) <= 4 &&
                            !(rEnd until gapEnd).any { lockedChar[it] }
                        ) {
                            val fill = charBio[pos]
                            for (k in rEnd until gapEnd) charBio[k] = fill
                            pos = gapEnd
                            continue
                        }
                        pos = rEnd
                    } else {
                        pos += 1
                    }
                }
            }

            // (d) Whole-line PS/Ad closure vs anti-mutilation guard
            for ((ls, le) in lineSpans) {
                if (le <= ls) continue
                val fired = (ls until le).map { charBio[it] }.filter { it != 0 }
                if (fired.isEmpty()) continue
                val lineLen = le - ls
                val lineStr = raw.substring(ls, le)
                val hasLineCue = LINE_AD_PS_CUE_RE.containsMatchIn(lineStr)
                if (!(ls until le).any { lockedChar[it] } && (
                        (hasLineCue && fired.size.toFloat() / lineLen.toFloat() >= 0.24f) ||
                            (fired.size.toFloat() / lineLen.toFloat() >= 0.60f && lineLen <= 180)
                    )
                ) {
                    val firstFiredPos = (ls until le).first { charBio[it] != 0 }
                    val prefixBeforeFired = raw.substring(ls, firstFiredPos).trimEnd()
                    val preserveStoryPrefix = prefixBeforeFired.length >= 6 &&
                        prefixBeforeFired.last() in "。！？…”」』" &&
                        !LINE_AD_PS_CUE_RE.containsMatchIn(prefixBeforeFired)
                    val closeStart = if (preserveStoryPrefix) firstFiredPos else ls
                    val fill = fired[0]
                    for (k in closeStart until le) charBio[k] = fill
                    continue
                }

                var pos = ls
                while (pos < le) {
                    if (charBio[pos] == 0) {
                        pos += 1
                        continue
                    }
                    var reEnd = pos + 1
                    while (reEnd < le && charBio[reEnd] != 0) reEnd += 1
                    val segStrip = raw.substring(pos, reEnd).trim()
                    val isClosedBrk = segStrip.length >= 3 &&
                        OPEN_TO_CLOSE_BRACKETS[segStrip.first()] == segStrip.last()
                    val isInlineWm = segStrip.length >= 4 && INLINE_WM_CUE_RE.containsMatchIn(segStrip)
                    val isTrailingPs = reEnd == le && segStrip.length >= 6 && LINE_AD_PS_CUE_RE.containsMatchIn(segStrip)
                    if (!(isClosedBrk || isInlineWm || isTrailingPs)) {
                        for (k in pos until reEnd) charBio[k] = 0
                    }
                    pos = reEnd
                }
            }

            for (idx in 1 until (l - 1)) {
                val sl = enc.slots[idx]
                if (sl.clueTypeId == CLUE_STAR_STRIPPED) continue
                pb[idx] = if (sl.tokenId == NL_ID || enc.entityLockMask[idx] == 1 || sl.origEnd <= sl.origStart) {
                    0
                } else {
                    charBio[sl.origStart]
                }
            }
        }

        // 2. Linguistic & Structural Boundary Invariants
        var remMissingCloseQuotes = maxOf(0, raw.count { it == '“' } - raw.count { it == '”' })
        for (idx in 1 until (l - 1)) {
            val bId = pbn[idx]
            if (bId == 0) continue
            val sl = enc.slots[idx]

            if (bId == BND_MERGE_NL_BREAK) {
                if (sl.tokenId != NL_ID || sl.origEnd <= sl.origStart) {
                    pbn[idx] = 0
                    continue
                }
                val nlPos = sl.origStart
                if ((nlPos > 0 && raw[nlPos - 1] == '\n') || (nlPos + 1 < n && raw[nlPos + 1] == '\n')) {
                    pbn[idx] = 0
                    continue
                }
                val li = findLineIdx(maxOf(0, nlPos - 1))
                if (li + 1 >= lineSpans.size) {
                    pbn[idx] = 0
                    continue
                }
                val (pls, ple) = lineSpans[li]
                val (nls, nle) = lineSpans[li + 1]
                val prevS = raw.substring(pls, ple).trim()
                val nextRaw = raw.substring(nls, nle)
                val nextS = nextRaw.trim()
                if (prevS.length < 14 ||
                    nextS.isEmpty() ||
                    prevS.last() in TERMINAL_OR_PAUSE_PUNCT ||
                    nextS.first() in "“‘（【《「『—第0123456789*＊[" ||
                    nextRaw.startsWith("  ") || nextRaw.startsWith("\t") || nextRaw.startsWith("\u3000")
                ) {
                    pbn[idx] = 0
                }
                continue
            }

            if (sl.origEnd <= 0) {
                pbn[idx] = 0
                continue
            }
            val anchorPos = minOf(n - 1, sl.origEnd - 1)
            val li = findLineIdx(anchorPos)
            val (ls, le) = lineSpans[li]
            val lineRaw = raw.substring(ls, le)
            val lineStrip = lineRaw.trim()
            val prefixOnLine = raw.substring(ls, minOf(le, sl.origEnd))

            if (bId == BND_INSERT_CLOSE_QUOTE || bId == BND_INSERT_CLOSE_QUOTE_NL) {
                val hasUnclosedQ = remMissingCloseQuotes > 0 &&
                    lineRaw.count { it == '“' } > lineRaw.count { it == '”' } &&
                    prefixOnLine.count { it == '“' } > prefixOnLine.count { it == '”' } &&
                    (sl.origEnd >= le || raw[sl.origEnd] != '”')
                if (!hasUnclosedQ) {
                    pbn[idx] = 0
                } else {
                    remMissingCloseQuotes -= 1
                    if (bId == BND_INSERT_CLOSE_QUOTE_NL && (le - ls) < 95) {
                        pbn[idx] = BND_INSERT_CLOSE_QUOTE
                    }
                }
                continue
            }

            if (bId == BND_INSERT_PERIOD || bId == BND_INSERT_PERIOD_NL) {
                val prevCh = raw[anchorPos]
                val nextCh = if (sl.origEnd < le) raw[sl.origEnd] else '\u0000'
                val inOpenParen =
                    prefixOnLine.count { it == '（' } > prefixOnLine.count { it == '）' } ||
                        prefixOnLine.count { it == '(' } > prefixOnLine.count { it == ')' } ||
                        prefixOnLine.count { it == '【' } > prefixOnLine.count { it == '】' }
                if (prevCh in ALL_PUNCT_SET ||
                    (nextCh != '\u0000' && nextCh in ALL_PUNCT_SET) ||
                    (lineStrip.length <= 14 && !lineStrip.contains('，')) ||
                    inOpenParen
                ) {
                    pbn[idx] = 0
                } else if (bId == BND_INSERT_PERIOD_NL && ((le - ls) < 95 || sl.origEnd >= le)) {
                    pbn[idx] = BND_INSERT_PERIOD
                }
                continue
            }

            if (bId == BND_INSERT_NL) {
                if ((le - ls) < 95 ||
                    sl.origEnd >= le ||
                    prefixOnLine.count { it == '“' } != prefixOnLine.count { it == '”' } ||
                    raw[anchorPos] !in "。！？…”’）】"
                ) {
                    pbn[idx] = 0
                }
            }
        }

        return Triple(pm, pb, pbn)
    }

    private fun buildLeadingOrigCandidates(origTid: Int, extraIds: IntArray, maxCandidates: Int): IntArray {
        val out = IntArray(minOf(maxCandidates, extraIds.size + 1))
        var count = 0
        out[count++] = origTid
        for (cid in extraIds) {
            if (count >= out.size) break
            if (cid != origTid) {
                var dup = false
                for (k in 0 until count) {
                    if (out[k] == cid) {
                        dup = true
                        break
                    }
                }
                if (!dup) out[count++] = cid
            }
        }
        return if (count == out.size) out else out.copyOf(count)
    }

    private fun wordpieceWithOffsets(
        word: String,
        wordStart: Int,
        charOrigStarts: List<Int>,
        charOrigEnds: List<Int>
    ): List<Triple<String, Int, Int>> {
        fun span(s: Int, e: Int): Pair<Int, Int> {
            return if (s < e && e <= charOrigEnds.size) {
                charOrigStarts[s] to charOrigEnds[e - 1]
            } else {
                (wordStart + s) to (wordStart + e)
            }
        }
        if (word.length > maxInputCharsPerWord) {
            val (so, eo) = span(0, word.length)
            return listOf(Triple("[UNK]", so, eo))
        }
        val out = ArrayList<Triple<String, Int, Int>>()
        var start = 0
        val n = word.length
        while (start < n) {
            var end = n
            var curTok: String? = null
            while (start < end) {
                val sub = word.substring(start, end)
                val cand = if (start > 0) "##$sub" else sub
                if (vocab.containsKey(cand)) {
                    curTok = cand
                    break
                }
                end -= 1
            }
            if (curTok == null) {
                val (so, eo) = span(start, start + 1)
                out.add(Triple("[UNK]", so, eo))
                start += 1
            } else {
                val (so, eo) = span(start, end)
                out.add(Triple(curTok, so, eo))
                start = end
            }
        }
        return out
    }

    companion object {
        const val EXPECTED_VOCAB_SIZE = 12000
        const val DEFAULT_MAX_CANDIDATES = 64
        const val DEFAULT_MAX_SEQ_LEN = 512

        const val PAD_ID = 0
        const val NL_ID = 8
        const val MIDDLE_DOT_ID = 18
        const val UNK_ID = 100
        const val CLS_ID = 101
        const val SEP_ID = 102
        const val MASK_ID = 103
        const val NL_TOKEN = "[NL]"

        const val CLUE_NONE = 0
        const val CLUE_TONE_1 = 1
        const val CLUE_TONE_2 = 2
        const val CLUE_TONE_3 = 3
        const val CLUE_TONE_4 = 4
        const val CLUE_TONELESS_PINYIN = 5
        const val CLUE_SPLIT_RADICAL = 6
        const val CLUE_GBK_OR_CENSOR_HOLE = 7
        const val CLUE_STAR_STRIPPED = 8
        const val CLUE_TRAD_VARIANT = 9

        const val BND_KEEP = 0
        const val BND_INSERT_NL = 1
        const val BND_INSERT_PERIOD = 2
        const val BND_INSERT_PERIOD_NL = 3
        const val BND_INSERT_CLOSE_QUOTE = 4
        const val BND_MERGE_NL_BREAK = 5
        const val BND_INSERT_CLOSE_QUOTE_NL = 6

        private val EMPTY_INTS = IntArray(0)

        private val BASE_V9_SPECIAL_TOKENS: Map<String, Int> = mapOf(
            "[PAD]" to 0,
            "[SINK]" to 1,
            "[PARA]" to 2,
            "[CTX_PREV]" to 3,
            "[CTX_NEXT]" to 4,
            "[ENT_PER]" to 5,
            "[ENT_LOC]" to 6,
            "[ENT_ORG]" to 7,
            "[UNK]" to 100,
            "[CLS]" to 101,
            "[SEP]" to 102,
            "[MASK]" to 103
        )

        private val SINGLE_CHAR_EXTRA_VOCAB: Set<Char> =
            ProofreadCharNormalizer.PROOFREAD_SPECIAL_SLOT_PLAN.keys
                .filter { it.length == 1 }
                .map { it[0] }
                .toSet()

        private val FOLDABLE_KINDS: Set<String> = setOf(
            "tone_pinyin",
            "toneless_pinyin",
            "split_radical",
            "star_interrupted",
            "gbk_qmark",
            "foreign_name_dot_qmark"
        )

        private val HALFWIDTH_PUNCT_CANDS: Map<Char, List<String>> = mapOf(
            ',' to listOf("，"),
            '.' to listOf("。", "·"),
            '?' to listOf("？", "·"),
            '!' to listOf("！"),
            ':' to listOf("："),
            ';' to listOf("；"),
            '(' to listOf("（"),
            ')' to listOf("）"),
            '"' to listOf("“", "”"),
            '\'' to listOf("‘", "’"),
            '[' to listOf("【"),
            ']' to listOf("】"),
            '~' to listOf("～")
        )

        private val INVISIBLE_SKIP_CHARS: Set<Char> =
            "\ufeff\u200b\u200c\u200d\u200e\u200f\u2060\u00ad\u0000\u001a\u0007\u007f".toSet()

        private val OPEN_TO_CLOSE_BRACKETS: Map<Char, Char> = mapOf(
            '(' to ')', '（' to '）', '[' to ']', '【' to '】'
        )

        private val ASCII_DOMAIN_TOKEN_RE = Regex("[A-Za-z0-9_./:\\-]{4,}")
        private val BRACKET_AD_PS_CUE_RE = Regex(
            "(?:本章未完|下一页|下一頁|继续阅读|未完待续|本章完|\\d+\\s*/\\s*\\d+\\s*[页頁]?|记住本站|记住域名|最新章节|笔趣|无弹窗|" +
                "手机阅读|全文免费|小说网|求票|求月票|推荐票|求收藏|求订阅|加更|打赏|作者有话|作者的话|ps[:：\\s]|" +
                "www\\.|\\.com\\b|\\.cc\\b|\\.net\\b|\\.la\\b|\\.org\\b|\\.info\\b)",
            RegexOption.IGNORE_CASE
        )
        private val LINE_AD_PS_CUE_RE = Regex(
            "(?:作者有话|作者的话|^\\s*ps[:：\\s]|求月票|求推荐票|求订阅|求收藏|求打赏|感谢.{1,16}(?:打赏|月票|盟主)|" +
                "加更.{0,8}章|本章未完|请点击下一页|未完待续|本章完|记住本站|记住域名|最新章节|笔趣阁|无弹窗|手机阅读|" +
                "全文免费阅读|小说网|www\\.|\\.com\\b|\\.cc\\b|\\.net\\b|\\.la\\b|\\.org\\b)",
            RegexOption.IGNORE_CASE
        )
        private val INLINE_WM_CUE_RE = Regex(
            "(?:www\\.|https?://|\\.[a-z]{2,4}\\b|[a-z0-9]{2,}\\s*[·.]\\s*(?:com|cc|net|la|org|tw|info)|" +
                "笔趣阁|小说网|中文网|文学网|读书网|书院|书屋|百镀一下|百度一下|最新章节|记住本站|无弹窗|" +
                "手机阅读|手机用户|浏览阅读|阅读体验|本章未完|继续阅读|[~`＊*]{2,})",
            RegexOption.IGNORE_CASE
        )
        private val TERMINAL_OR_PAUSE_PUNCT: Set<Char> = "，、。！？；：…”’）】》—…~?!;:,)】]>」』".toSet()
        private val ALL_PUNCT_SET: Set<Char> = "，、；：？！。…—~“”‘’（）【】《》,.!?:;()[]<>「」『』".toSet()

        fun fromVocabFile(vocabFile: File): ProofreadTokenizer {
            return ProofreadTokenizer(vocabFile.readLines(Charsets.UTF_8))
        }

        private fun isChineseCodePoint(cp: Int): Boolean {
            return (cp in 0x4E00..0x9FFF) ||
                (cp in 0x3400..0x4DBF) ||
                (cp in 0x20000..0x2A6DF) ||
                (cp in 0x2A700..0x2B73F) ||
                (cp in 0x2B740..0x2B81F) ||
                (cp in 0x2B820..0x2CEAF) ||
                (cp in 0xF900..0xFAFF) ||
                (cp in 0x2F800..0x2FA1F)
        }

        private fun isControlChar(ch: Char): Boolean {
            if (ch == '\t' || ch == '\n' || ch == '\r') return false
            val type = Character.getType(ch)
            return type == Character.CONTROL.toInt() ||
                type == Character.FORMAT.toInt() ||
                type == Character.PRIVATE_USE.toInt() ||
                type == Character.SURROGATE.toInt()
        }

        private fun isUnicodeSpaceSeparator(ch: Char): Boolean {
            val type = Character.getType(ch)
            return type == Character.SPACE_SEPARATOR.toInt() ||
                type == Character.LINE_SEPARATOR.toInt() ||
                type == Character.PARAGRAPH_SEPARATOR.toInt()
        }

        private fun isPunctuationChar(ch: Char): Boolean {
            val cp = ch.code
            if ((cp in 33..47) || (cp in 58..64) || (cp in 91..96) || (cp in 123..126)) return true
            val type = Character.getType(ch)
            return type == Character.CONNECTOR_PUNCTUATION.toInt() ||
                type == Character.DASH_PUNCTUATION.toInt() ||
                type == Character.START_PUNCTUATION.toInt() ||
                type == Character.END_PUNCTUATION.toInt() ||
                type == Character.INITIAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.FINAL_QUOTE_PUNCTUATION.toInt() ||
                type == Character.OTHER_PUNCTUATION.toInt()
        }
    }
}
