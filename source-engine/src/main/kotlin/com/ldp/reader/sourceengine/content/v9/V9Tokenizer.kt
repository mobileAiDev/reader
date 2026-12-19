package com.ldp.reader.sourceengine.content.v9

import java.io.File
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

/**
 * Packed chapter sequence produced by [V9Tokenizer.packChapter].
 *
 * Layout: `[CTX_PREV] + prev_tail(<=160) + ([PARA] + p_k)+ + [CTX_NEXT] + next_head(<=160)`.
 * Segment IDs follow `ml/model/tokenizer.py`: `1` for `[CTX_PREV] + prev_tail`,
 * `2` for `([PARA] + p_k)+`, `3` for `[CTX_NEXT] + next_head`, and `0` for `[PAD]`.
 */
data class V9EncodedChapter(
    val inputIds: IntArray,
    val attentionMask: IntArray,
    val segmentIds: IntArray,
    val paraPositions: IntArray,
    val paraMask: FloatArray,
    val mergedParagraphIndices: List<IntRange>,
    val actualSeqLen: Int,
    val actualNumParas: Int,
    val wasTruncated: Boolean = false
) {
    /** Maps an original paragraph index to its emitted slot index, or `-1` if not mapped. */
    fun slotForOriginalParagraph(originalIndex: Int): Int {
        for (slotIdx in mergedParagraphIndices.indices) {
            if (originalIndex in mergedParagraphIndices[slotIdx]) {
                return slotIdx
            }
        }
        return -1
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is V9EncodedChapter) return false
        return actualSeqLen == other.actualSeqLen &&
            actualNumParas == other.actualNumParas &&
            wasTruncated == other.wasTruncated &&
            inputIds.contentEquals(other.inputIds) &&
            attentionMask.contentEquals(other.attentionMask) &&
            segmentIds.contentEquals(other.segmentIds) &&
            paraPositions.contentEquals(other.paraPositions) &&
            paraMask.contentEquals(other.paraMask) &&
            mergedParagraphIndices == other.mergedParagraphIndices
    }

    override fun hashCode(): Int {
        var result = inputIds.contentHashCode()
        result = 31 * result + attentionMask.contentHashCode()
        result = 31 * result + segmentIds.contentHashCode()
        result = 31 * result + paraPositions.contentHashCode()
        result = 31 * result + paraMask.contentHashCode()
        result = 31 * result + mergedParagraphIndices.hashCode()
        result = 31 * result + actualSeqLen
        result = 31 * result + actualNumParas
        result = 31 * result + wasTruncated.hashCode()
        return result
    }
}

/**
 * Pure-Kotlin RoFormerV2-compatible BERT WordPiece tokenizer and deterministic chapter packer.
 *
 * Parity-aligned with `ml/model/tokenizer.py`:
 * - Atomic recognition of V9 special tokens (`[ENT_PER]`, `[ENT_LOC]`, `[ENT_ORG]`, etc.).
 * - Exact BERT BasicTokenizer (control/whitespace clean, CJK character isolation, lowercase,
 *   NFD accent stripping, punctuation splitting) + greedy WordPiece (`maxInputCharsPerWord = 100`).
 * - Deterministic paragraph merging when `P > maxParas` and proportional budget allocation
 *   with 60%-head / 40%-tail slicing when packed length exceeds `maxSeqLen`.
 */
class V9Tokenizer(
    vocabLines: List<String>,
    private val doLowerCase: Boolean = true,
    private val maxInputCharsPerWord: Int = DEFAULT_MAX_INPUT_CHARS_PER_WORD
) {
    private val vocab: Map<String, Int>
    private val idToToken: List<String>

    init {
        val cleanedLines = vocabLines
            .map { line -> line.trimEnd('\r', '\n') }
            .dropLastWhile { it.isEmpty() }
        require(cleanedLines.size >= MIN_VOCAB_SIZE) {
            "V9 vocab must contain at least $MIN_VOCAB_SIZE entries, got ${cleanedLines.size}"
        }
        val map = LinkedHashMap<String, Int>(cleanedLines.size * 2)
        cleanedLines.forEachIndexed { index, token ->
            if (token.isNotEmpty()) {
                map[token] = index
            }
        }
        validateFixedSpecialToken(cleanedLines, PAD_ID, TOKEN_PAD)
        validateReservedOrSpecial(cleanedLines, SINK_ID, TOKEN_SINK, 1)
        validateReservedOrSpecial(cleanedLines, PARA_ID, TOKEN_PARA, 2)
        validateReservedOrSpecial(cleanedLines, CTX_PREV_ID, TOKEN_CTX_PREV, 3)
        validateReservedOrSpecial(cleanedLines, CTX_NEXT_ID, TOKEN_CTX_NEXT, 4)
        validateReservedOrSpecial(cleanedLines, ENT_PER_ID, TOKEN_ENT_PER, 5)
        validateReservedOrSpecial(cleanedLines, ENT_LOC_ID, TOKEN_ENT_LOC, 6)
        validateReservedOrSpecial(cleanedLines, ENT_ORG_ID, TOKEN_ENT_ORG, 7)
        validateFixedSpecialToken(cleanedLines, UNK_ID, TOKEN_UNK)
        validateFixedSpecialToken(cleanedLines, CLS_ID, TOKEN_CLS)
        validateFixedSpecialToken(cleanedLines, SEP_ID, TOKEN_SEP)
        validateFixedSpecialToken(cleanedLines, MASK_ID, TOKEN_MASK)

        // Bind custom V9 special token slots deterministically.
        FIXED_SPECIAL_TOKENS.forEach { (token, id) -> map[token] = id }

        vocab = map
        idToToken = cleanedLines
    }

    /** Number of token slots in the loaded vocabulary. */
    val vocabSize: Int
        get() = idToToken.size

    /** Tokenizes [text] into WordPiece token strings while preserving atomic special tokens. */
    fun tokenize(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val pieces = ArrayList<String>()
        for (segment in splitAtomicSpecialTokens(text)) {
            if (segment.isAtomicSpecial) {
                pieces.add(segment.text)
            } else {
                for (basicToken in basicTokenize(segment.text)) {
                    pieces.addAll(wordPieceStrings(basicToken))
                }
            }
        }
        return pieces
    }

    /** Encodes [text] into vocabulary token IDs without `[CLS]`/`[SEP]` framing. */
    fun encodeIds(text: String): IntArray {
        val tokens = tokenize(text)
        return IntArray(tokens.size) { index -> vocab[tokens[index]] ?: UNK_ID }
    }

    /** Encodes a single sequence `[CLS] + tokens + [SEP]` up to [maxTokens]. */
    fun encodeSingle(text: String, maxTokens: Int = DEFAULT_MAX_SEQ_LEN, padToMaxTokens: Boolean = false): IntArray {
        require(maxTokens >= 4) { "maxTokens must be at least 4, got $maxTokens" }
        val contentIds = encodeIds(text)
        val keep = minOf(contentIds.size, maxTokens - 2)
        val outSize = if (padToMaxTokens) maxTokens else keep + 2
        val out = IntArray(outSize) { PAD_ID }
        out[0] = CLS_ID
        for (i in 0 until keep) {
            out[i + 1] = contentIds[i]
        }
        out[keep + 1] = SEP_ID
        return out
    }

    /** Looks up a token ID for [token], or returns null if absent. */
    fun tokenToId(token: String): Int? = vocab[token]

    /**
     * Packs flanking context and chapter paragraphs into the V9 model input layout:
     * `[CTX_PREV] + prev_tail(<=160) + ([PARA] + p_k)+ + [CTX_NEXT] + next_head(<=160)`.
     *
     * Matches `ml/model/tokenizer.py` exactly:
     * 1. Encodes `prevTail` (last `<=160` tokens), `nextHead` (first `<=160` tokens), and paragraphs.
     * 2. Merges consecutive pairs minimizing `(len[i] + len[i+1], max(len[i], len[i+1]), i)` until `<= maxParas`.
     * 3. If total tokens > `maxSeqLen`, shrinks context tokens to `<=120`, then allocates paragraph body budgets
     *    proportionally with minimum reservation (`min(len_p, 8)`) and largest-remainder tie-breaking,
     *    slicing oversized paragraphs with `head = ceil(0.6 * cap)` and `tail = cap - head`.
     */
    fun packChapter(
        prevTail: String?,
        paragraphs: List<String>,
        nextHead: String?,
        maxSeqLen: Int = DEFAULT_MAX_SEQ_LEN,
        maxParas: Int = DEFAULT_MAX_PARAS,
        padToMaxSeqLen: Boolean = false,
        padToMaxParas: Boolean = false
    ): V9EncodedChapter {
        require(maxSeqLen >= 4) { "maxSeqLen must be at least 4, got $maxSeqLen" }
        require(maxParas >= 1) { "maxParas must be at least 1, got $maxParas" }

        var prevTokens = if (!prevTail.isNullOrEmpty()) encodeIds(prevTail) else IntArray(0)
        if (prevTokens.size > DEFAULT_CONTEXT_MAX_TOKENS) {
            prevTokens = prevTokens.copyOfRange(prevTokens.size - DEFAULT_CONTEXT_MAX_TOKENS, prevTokens.size)
        }
        var nextTokens = if (!nextHead.isNullOrEmpty()) encodeIds(nextHead) else IntArray(0)
        if (nextTokens.size > DEFAULT_CONTEXT_MAX_TOKENS) {
            nextTokens = nextTokens.copyOfRange(0, DEFAULT_CONTEXT_MAX_TOKENS)
        }

        val initialSlots = paragraphs.mapIndexed { idx, para ->
            ParaSlot(origRange = idx..idx, tokens = encodeIds(para))
        }
        val rawParaCount = initialSlots.size
        val rawBodyTokens = initialSlots.sumOf { it.tokens.size }
        val initialNumSlots = minOf(rawParaCount, maxParas)
        val fitsWithoutTruncation =
            (2 + initialNumSlots + prevTokens.size + rawBodyTokens + nextTokens.size) <= maxSeqLen

        val effectiveMaxParas = if (fitsWithoutTruncation) {
            maxParas
        } else {
            if (prevTokens.size > SHRUNK_CONTEXT_MAX_TOKENS) {
                prevTokens = prevTokens.copyOfRange(prevTokens.size - SHRUNK_CONTEXT_MAX_TOKENS, prevTokens.size)
            }
            if (nextTokens.size > SHRUNK_CONTEXT_MAX_TOKENS) {
                nextTokens = nextTokens.copyOfRange(0, SHRUNK_CONTEXT_MAX_TOKENS)
            }
            val estBodyBudget = maxOf(0, maxSeqLen - 2 - prevTokens.size - nextTokens.size)
            val isOmnibus = rawBodyTokens > OMNIBUS_RAW_BODY_TOKEN_THRESHOLD &&
                rawBodyTokens > 2 * maxOf(1, estBodyBudget)
            val tokensPerSlot = if (isOmnibus) {
                TOKENS_PER_ADAPTIVE_SLOT_OMNIBUS
            } else {
                TOKENS_PER_ADAPTIVE_SLOT
            }
            minOf(maxParas, maxOf(MIN_ADAPTIVE_MAX_PARAS, estBodyBudget / tokensPerSlot))
        }

        val mergedSlots = if (initialSlots.size > effectiveMaxParas) {
            mergeParagraphSlots(initialSlots, effectiveMaxParas)
        } else {
            initialSlots
        }

        val numParas = mergedSlots.size
        val overhead = 2 + numParas // [CTX_PREV], [CTX_NEXT], and P x [PARA]
        var totalLen = overhead + prevTokens.size + mergedSlots.sumOf { it.tokens.size } + nextTokens.size

        if (totalLen > maxSeqLen) {
            if (prevTokens.size > SHRUNK_CONTEXT_MAX_TOKENS) {
                prevTokens = prevTokens.copyOfRange(prevTokens.size - SHRUNK_CONTEXT_MAX_TOKENS, prevTokens.size)
            }
            if (nextTokens.size > SHRUNK_CONTEXT_MAX_TOKENS) {
                nextTokens = nextTokens.copyOfRange(0, SHRUNK_CONTEXT_MAX_TOKENS)
            }
            totalLen = overhead + prevTokens.size + mergedSlots.sumOf { it.tokens.size } + nextTokens.size
        }

        val wasTruncated = (totalLen > maxSeqLen) ||
            (rawParaCount > effectiveMaxParas && effectiveMaxParas < maxParas)

        val finalSlots = if (totalLen > maxSeqLen) {
            if (overhead + prevTokens.size + nextTokens.size > maxSeqLen) {
                val ctxBudget = maxOf(0, maxSeqLen - overhead)
                val prevCap = minOf(prevTokens.size, ctxBudget / 2)
                val nextCap = minOf(nextTokens.size, ctxBudget - prevCap)
                prevTokens = if (prevCap > 0) prevTokens.copyOfRange(prevTokens.size - prevCap, prevTokens.size) else IntArray(0)
                nextTokens = if (nextCap > 0) nextTokens.copyOfRange(0, nextCap) else IntArray(0)
            }
            val paraBudget = maxOf(0, maxSeqLen - overhead - prevTokens.size - nextTokens.size)
            if (numParas > 0) allocateAndSliceParagraphs(mergedSlots, paraBudget) else mergedSlots
        } else {
            mergedSlots
        }

        val actualSeqLen = overhead + prevTokens.size + finalSlots.sumOf { it.tokens.size } + nextTokens.size
        val seqArrayLen = if (padToMaxSeqLen && actualSeqLen < maxSeqLen) maxSeqLen else actualSeqLen
        val paraArrayLen = if (padToMaxParas && numParas < maxParas) maxParas else numParas

        val inputIds = IntArray(seqArrayLen) { PAD_ID }
        val attentionMask = IntArray(seqArrayLen) { 0 }
        val segmentIds = IntArray(seqArrayLen) { SEGMENT_PAD }
        val paraPositions = IntArray(paraArrayLen) { 0 }
        val paraMask = FloatArray(paraArrayLen) { 0f }

        var cursor = 0
        // [CTX_PREV] + prev_tail -> segment 1
        inputIds[cursor] = CTX_PREV_ID
        attentionMask[cursor] = 1
        segmentIds[cursor] = SEGMENT_PREV
        cursor += 1
        for (id in prevTokens) {
            inputIds[cursor] = id
            attentionMask[cursor] = 1
            segmentIds[cursor] = SEGMENT_PREV
            cursor += 1
        }

        // ([PARA] + p_k)+ -> segment 2
        val mergedRanges = ArrayList<IntRange>(numParas)
        finalSlots.forEachIndexed { slotIdx, slot ->
            paraPositions[slotIdx] = cursor
            paraMask[slotIdx] = 1f
            inputIds[cursor] = PARA_ID
            attentionMask[cursor] = 1
            segmentIds[cursor] = SEGMENT_BODY
            cursor += 1
            for (id in slot.tokens) {
                inputIds[cursor] = id
                attentionMask[cursor] = 1
                segmentIds[cursor] = SEGMENT_BODY
                cursor += 1
            }
            mergedRanges.add(slot.origRange)
        }

        // [CTX_NEXT] + next_head -> segment 3
        inputIds[cursor] = CTX_NEXT_ID
        attentionMask[cursor] = 1
        segmentIds[cursor] = SEGMENT_NEXT
        cursor += 1
        for (id in nextTokens) {
            inputIds[cursor] = id
            attentionMask[cursor] = 1
            segmentIds[cursor] = SEGMENT_NEXT
            cursor += 1
        }

        return V9EncodedChapter(
            inputIds = inputIds,
            attentionMask = attentionMask,
            segmentIds = segmentIds,
            paraPositions = paraPositions,
            paraMask = paraMask,
            mergedParagraphIndices = mergedRanges,
            actualSeqLen = actualSeqLen,
            actualNumParas = numParas,
            wasTruncated = wasTruncated
        )
    }

    private fun mergeParagraphSlots(slots: List<ParaSlot>, maxParas: Int): List<ParaSlot> {
        val current = ArrayList(slots)
        while (current.size > maxParas) {
            var bestIdx = 0
            var bestSum = current[0].tokens.size + current[1].tokens.size
            var bestMax = maxOf(current[0].tokens.size, current[1].tokens.size)
            for (i in 1 until current.size - 1) {
                val sum = current[i].tokens.size + current[i + 1].tokens.size
                val maxLen = maxOf(current[i].tokens.size, current[i + 1].tokens.size)
                if (sum < bestSum || (sum == bestSum && maxLen < bestMax)) {
                    bestSum = sum
                    bestMax = maxLen
                    bestIdx = i
                }
            }
            val left = current[bestIdx]
            val right = current[bestIdx + 1]
            val mergedTokens = IntArray(left.tokens.size + right.tokens.size)
            left.tokens.copyInto(mergedTokens, destinationOffset = 0)
            right.tokens.copyInto(mergedTokens, destinationOffset = left.tokens.size)
            current[bestIdx] = ParaSlot(
                origRange = left.origRange.first..right.origRange.last,
                tokens = mergedTokens
            )
            current.removeAt(bestIdx + 1)
        }
        return current
    }

    private fun allocateAndSliceParagraphs(
        slots: List<ParaSlot>,
        budget: Int,
        minTokensPerPara: Int = MIN_TOKENS_PER_PARA_BUDGET
    ): List<ParaSlot> {
        val numParas = slots.size
        val lengths = IntArray(numParas) { i -> slots[i].tokens.size }
        val totalTokens = lengths.sum()
        if (totalTokens <= budget) return slots
        if (budget <= 0 || numParas == 0) {
            return slots.map { ParaSlot(it.origRange, IntArray(0)) }
        }

        val base = IntArray(numParas) { i -> minOf(lengths[i], minTokensPerPara) }
        val sumBase = base.sum()
        val alloc: IntArray
        val remBudget: Int
        if (sumBase <= budget) {
            alloc = base
            remBudget = budget - sumBase
        } else {
            alloc = IntArray(numParas)
            remBudget = budget
        }

        if (remBudget > 0) {
            val needs = IntArray(numParas) { i -> lengths[i] - alloc[i] }
            val totalNeed = needs.sum()
            if (totalNeed > 0) {
                val remainders = ArrayList<RemainderItem>(numParas)
                var used = 0
                for (i in 0 until numParas) {
                    val need = needs[i]
                    if (need <= 0) {
                        remainders.add(RemainderItem(0L, i))
                        continue
                    }
                    val numer = remBudget.toLong() * need.toLong()
                    val extra = (numer / totalNeed.toLong()).toInt()
                    val rem = numer % totalNeed.toLong()
                    alloc[i] += extra
                    used += extra
                    remainders.add(RemainderItem(rem, i))
                }

                var leftover = remBudget - used
                if (leftover > 0) {
                    remainders.sortWith(compareByDescending<RemainderItem> { it.rem }.thenBy { it.index })
                    for (item in remainders) {
                        if (leftover <= 0) break
                        if (alloc[item.index] < lengths[item.index]) {
                            alloc[item.index] += 1
                            leftover -= 1
                        }
                    }
                }
            }
        }

        return slots.mapIndexed { i, slot ->
            val cap = alloc[i]
            val pt = slot.tokens
            when {
                cap <= 0 -> ParaSlot(slot.origRange, IntArray(0))
                pt.size <= cap -> slot
                else -> ParaSlot(slot.origRange, pt.copyOfRange(0, cap))
            }
        }
    }

    private fun splitAtomicSpecialTokens(text: String): List<TextSegment> {
        val segments = ArrayList<TextSegment>()
        var cursor = 0
        while (cursor < text.length) {
            var earliestStart = Int.MAX_VALUE
            var matchedToken: String? = null
            for (token in ATOMIC_SPECIAL_STRINGS) {
                val idx = text.indexOf(token, cursor)
                if (idx >= 0 && (idx < earliestStart || (idx == earliestStart && token.length > (matchedToken?.length ?: 0)))) {
                    earliestStart = idx
                    matchedToken = token
                }
            }
            if (matchedToken == null) {
                segments.add(TextSegment(text.substring(cursor), isAtomicSpecial = false))
                break
            }
            if (earliestStart > cursor) {
                segments.add(TextSegment(text.substring(cursor, earliestStart), isAtomicSpecial = false))
            }
            segments.add(TextSegment(matchedToken, isAtomicSpecial = true))
            cursor = earliestStart + matchedToken.length
        }
        return segments
    }

    private fun basicTokenize(text: String): List<String> {
        val cleanedAndCjkIsolated = buildString(text.length * 2) {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val step = Character.charCount(cp)
                when {
                    cp == 0 || cp == 0xFFFD || isControlChar(cp) -> Unit
                    isBertWhitespace(cp) -> append(' ')
                    isCjkCodePoint(cp) -> {
                        append(' ')
                        appendCodePoint(cp)
                        append(' ')
                    }
                    else -> appendCodePoint(cp)
                }
                i += step
            }
        }
        val origTokens = whitespaceTokenize(cleanedAndCjkIsolated)
        val splitTokens = ArrayList<String>(origTokens.size)
        for (rawTok in origTokens) {
            val normalized = if (doLowerCase) {
                stripAccents(rawTok.lowercase(Locale.ROOT))
            } else {
                rawTok
            }
            splitOnPunctuation(normalized, splitTokens)
        }
        return splitTokens
    }

    private fun whitespaceTokenize(text: String): List<String> {
        val tokens = ArrayList<String>()
        var start = -1
        for (i in text.indices) {
            if (isPythonWhitespaceChar(text[i])) {
                if (start >= 0) {
                    tokens.add(text.substring(start, i))
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
        }
        if (start >= 0) {
            tokens.add(text.substring(start))
        }
        return tokens
    }

    private fun stripAccents(token: String): String {
        val nfd = Normalizer.normalize(token, Normalizer.Form.NFD)
        var hasMark = false
        var i = 0
        while (i < nfd.length) {
            val cp = nfd.codePointAt(i)
            if (Character.getType(cp) == Character.NON_SPACING_MARK.toInt()) {
                hasMark = true
                break
            }
            i += Character.charCount(cp)
        }
        if (!hasMark) return nfd
        return buildString(nfd.length) {
            var j = 0
            while (j < nfd.length) {
                val cp = nfd.codePointAt(j)
                if (Character.getType(cp) != Character.NON_SPACING_MARK.toInt()) {
                    appendCodePoint(cp)
                }
                j += Character.charCount(cp)
            }
        }
    }

    private fun splitOnPunctuation(token: String, out: MutableList<String>) {
        if (token.isEmpty()) return
        val buf = StringBuilder()
        var i = 0
        while (i < token.length) {
            val cp = token.codePointAt(i)
            val step = Character.charCount(cp)
            if (isBertPunctuation(cp)) {
                if (buf.isNotEmpty()) {
                    out.add(buf.toString())
                    buf.setLength(0)
                }
                out.add(String(Character.toChars(cp)))
            } else {
                buf.appendCodePoint(cp)
            }
            i += step
        }
        if (buf.isNotEmpty()) {
            out.add(buf.toString())
        }
    }

    private fun wordPieceStrings(token: String): List<String> {
        if (token.length > maxInputCharsPerWord) return listOf(TOKEN_UNK)
        val pieces = ArrayList<String>()
        var start = 0
        while (start < token.length) {
            var end = token.length
            var matched: String? = null
            while (start < end) {
                val sub = token.substring(start, end)
                val piece = if (start == 0) sub else "##$sub"
                if (vocab.containsKey(piece)) {
                    matched = piece
                    break
                }
                end -= 1
            }
            if (matched == null) {
                return listOf(TOKEN_UNK)
            }
            pieces.add(matched)
            start = end
        }
        return pieces
    }

    private fun isPythonWhitespaceChar(ch: Char): Boolean {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || Character.isWhitespace(ch)
    }

    private fun isBertWhitespace(cp: Int): Boolean {
        if (cp == ' '.code || cp == '\t'.code || cp == '\n'.code || cp == '\r'.code) return true
        return Character.getType(cp) == Character.SPACE_SEPARATOR.toInt()
    }

    private fun isControlChar(cp: Int): Boolean {
        if (cp == '\t'.code || cp == '\n'.code || cp == '\r'.code) return false
        return when (Character.getType(cp)) {
            Character.CONTROL.toInt(),
            Character.FORMAT.toInt(),
            Character.PRIVATE_USE.toInt(),
            Character.SURROGATE.toInt(),
            Character.UNASSIGNED.toInt() -> true
            else -> false
        }
    }

    private fun isCjkCodePoint(cp: Int): Boolean {
        return cp in 0x4E00..0x9FFF ||
            cp in 0x3400..0x4DBF ||
            cp in 0x20000..0x2A6DF ||
            cp in 0x2A700..0x2B73F ||
            cp in 0x2B740..0x2B81F ||
            cp in 0x2B820..0x2CEAF ||
            cp in 0xF900..0xFAFF ||
            cp in 0x2F800..0x2FA1F
    }

    private fun isBertPunctuation(cp: Int): Boolean {
        if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
        return when (Character.getType(cp)) {
            Character.CONNECTOR_PUNCTUATION.toInt(),
            Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(),
            Character.END_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
            Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt() -> true
            else -> false
        }
    }

    private fun validateFixedSpecialToken(lines: List<String>, expectedId: Int, expectedToken: String) {
        val actual = lines[expectedId]
        require(actual == expectedToken) {
            "Expected vocab[$expectedId] == '$expectedToken', got '$actual'"
        }
    }

    private fun validateReservedOrSpecial(
        lines: List<String>,
        expectedId: Int,
        specialToken: String,
        unusedIndex: Int
    ) {
        val actual = lines[expectedId]
        val unusedAlias = "[unused$unusedIndex]"
        require(actual == specialToken || actual == unusedAlias) {
            "Expected vocab[$expectedId] == '$specialToken' or '$unusedAlias', got '$actual'"
        }
    }

    private data class TextSegment(
        val text: String,
        val isAtomicSpecial: Boolean
    )

    private data class ParaSlot(
        val origRange: IntRange,
        val tokens: IntArray
    )

    private data class RemainderItem(
        val rem: Long,
        val index: Int
    )

    companion object {
        const val PAD_ID = 0
        const val SINK_ID = 1
        const val PARA_ID = 2
        const val CTX_PREV_ID = 3
        const val CTX_NEXT_ID = 4
        const val ENT_PER_ID = 5
        const val ENT_LOC_ID = 6
        const val ENT_ORG_ID = 7
        const val UNK_ID = 100
        const val CLS_ID = 101
        const val SEP_ID = 102
        const val MASK_ID = 103

        const val TOKEN_PAD = "[PAD]"
        const val TOKEN_SINK = "[SINK]"
        const val TOKEN_PARA = "[PARA]"
        const val TOKEN_CTX_PREV = "[CTX_PREV]"
        const val TOKEN_CTX_NEXT = "[CTX_NEXT]"
        const val TOKEN_ENT_PER = "[ENT_PER]"
        const val TOKEN_ENT_LOC = "[ENT_LOC]"
        const val TOKEN_ENT_ORG = "[ENT_ORG]"
        const val TOKEN_UNK = "[UNK]"
        const val TOKEN_CLS = "[CLS]"
        const val TOKEN_SEP = "[SEP]"
        const val TOKEN_MASK = "[MASK]"

        const val DEFAULT_MAX_SEQ_LEN = 1280
        const val DEFAULT_MAX_PARAS = 96
        const val DEFAULT_CONTEXT_MAX_TOKENS = 160
        const val SHRUNK_CONTEXT_MAX_TOKENS = 120
        const val MIN_TOKENS_PER_PARA_BUDGET = 16
        private const val MIN_ADAPTIVE_MAX_PARAS = 12
        private const val TOKENS_PER_ADAPTIVE_SLOT = 28
        private const val TOKENS_PER_ADAPTIVE_SLOT_OMNIBUS = 96
        private const val OMNIBUS_RAW_BODY_TOKEN_THRESHOLD = 5500

        const val SEGMENT_PAD = 0
        const val SEGMENT_PREV = 1
        const val SEGMENT_BODY = 2
        const val SEGMENT_NEXT = 3

        private const val MIN_VOCAB_SIZE = 104
        private const val DEFAULT_MAX_INPUT_CHARS_PER_WORD = 100

        private val FIXED_SPECIAL_TOKENS = mapOf(
            TOKEN_PAD to PAD_ID,
            TOKEN_SINK to SINK_ID,
            TOKEN_PARA to PARA_ID,
            TOKEN_CTX_PREV to CTX_PREV_ID,
            TOKEN_CTX_NEXT to CTX_NEXT_ID,
            TOKEN_ENT_PER to ENT_PER_ID,
            TOKEN_ENT_LOC to ENT_LOC_ID,
            TOKEN_ENT_ORG to ENT_ORG_ID,
            TOKEN_UNK to UNK_ID,
            TOKEN_CLS to CLS_ID,
            TOKEN_SEP to SEP_ID,
            TOKEN_MASK to MASK_ID
        )

        private val ATOMIC_SPECIAL_STRINGS = FIXED_SPECIAL_TOKENS.keys
            .sortedByDescending { it.length }

        /** Loads a [V9Tokenizer] from a UTF-8 `vocab.txt` [File]. */
        fun fromVocabFile(vocabFile: File): V9Tokenizer {
            return V9Tokenizer(vocabFile.readLines(Charsets.UTF_8))
        }

        /** Loads a [V9Tokenizer] from a UTF-8 `vocab.txt` [InputStream]. */
        fun fromStream(inputStream: InputStream): V9Tokenizer {
            val lines = inputStream.bufferedReader(Charsets.UTF_8).readLines()
            return V9Tokenizer(lines)
        }
    }
}
