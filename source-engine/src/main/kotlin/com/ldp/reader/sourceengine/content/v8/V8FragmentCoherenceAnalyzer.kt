package com.ldp.reader.sourceengine.content.v8

import com.ldp.reader.sourceengine.content.STRICT_HTML_TAG_REGEX

internal data class V8FragmentSoupResult(
    val confirmed: Boolean,
    val suspect: Boolean,
    val splitOffset: Int? = null,
    val hardBreak: Boolean = false,
    val hardBreakOffset: Int? = null,
    val tailRepeatRatio: Double = 1.0,
    val tailRepeat3Ratio: Double = 1.0,
    val maxBigramParaRatio: Double = 1.0,
    val adjJumpRatio: Double = 0.0,
    val distinctForeignNames: Int = 0,
    val foreignNamesPer1k: Double = 0.0,
    val singletonNameRatio: Double = 0.0,
    val tailOwnCastScore: Double = 0.0,
    val tailOwnWorldHits: Int = 0,
    val lengthCliffRatio: Double = 1.0,
    val intraWindowRefDrop: Double = 0.0,
    val abruptEnding: Boolean = false,
    val maxForeignNameParaCount: Int = 0,
    val reasonSummary: String = "none"
)

internal object V8FragmentCoherenceAnalyzer {
    private val CLEANER_HTML_BR = Regex("""(?i)<\s*(?:br|/p)\s*/?\s*>""")
    private val CLEANER_HTML_TAG = STRICT_HTML_TAG_REGEX
    private val SCENE_DIVIDER_REGEX = Regex("""^[*=\-~—_#·•\s]{2,}$""")
    private val HEADING_LINE_REGEX = Regex("""^第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话].{0,28}$""")
    private val TRAILING_WATERMARK_REGEX = Regex("""^.*([。！？…!?.”’"』」】》)）])([\u4e00-\u9fffA-Za-z0-9]{1,4})$""")
    private val PAGINATED_TITLE_REGEX = Regex(
        """(?i)(?:[（(\[]\s*(?:\d+\s*/\s*\d+|上|中|下|\d+)\s*[）)\]]|第\s*[0-9一二三四五六七八九十]+\s*/\s*[0-9一二三四五六七八九十]+\s*页|(?:^|\s)[上中下]篇(?:\s|$))"""
    )
    private val CHAPTER_END_TAG_REGEX = Regex("""[（(]?(?:本章完|完|待续)[)）]?$""")
    private val TRAILING_INVISIBLE_REGEX = Regex("""[\u200b-\u200f\ufeff\u00a0\s]+$""")

    private val TERMINAL_PUNCT = charArrayOf(
        '。', '！', '？', '…', '!', '?', '.', '”', '’', '"', '』', '」', '】', '》', ')', '）',
        '~', '—', ':', '：', ';', '；'
    )

    private val STOP_BIGRAMS = setOf(
        "我们", "你们", "他们", "她们", "它们", "这个", "那个", "这些", "那些", "这里", "那里", "自己", "什么", "怎么",
        "为什", "因为", "所以", "如果", "虽然", "但是", "而且", "然后", "就是", "可以", "没有", "不是", "已经", "一下",
        "一些", "一个", "一样", "一直", "一起", "一边", "一面", "知道", "看到", "听到", "想到", "觉得", "认为", "发现",
        "开始", "出现", "突然", "忽然", "一声", "一道", "一片", "一阵", "来说", "说道", "笑道", "问道", "答道", "沉声",
        "时候", "现在", "不过", "只是", "还是", "或者", "甚至", "似乎", "仿佛", "竟然", "居然", "果然", "原来", "其实",
        "此时", "此刻", "这样", "那样", "这么", "那么", "其中", "之中", "之后", "之前", "左右", "上下", "大小", "多少"
    )

    fun extractKeptLines(text: String): Pair<List<String>, List<Int>> {
        if (text.isBlank()) return emptyList<String>() to emptyList()
        val normalized = text
            .replace(CLEANER_HTML_BR, "\n")
            .replace(CLEANER_HTML_TAG, "")
            .replace('\u00a0', ' ')
            .replace("&nbsp;", " ")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val kept = ArrayList<String>()
        val offsets = ArrayList<Int>()
        var cursor = 0
        normalized.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isNotBlank()) {
                kept.add(trimmed)
                offsets.add(cursor)
                cursor += trimmed.length
            }
        }
        return kept to offsets
    }

    fun isPaginatedOrPartTitle(chapterTitle: String): Boolean {
        val trimmed = chapterTitle.trim()
        return trimmed.isNotEmpty() && PAGINATED_TITLE_REGEX.containsMatchIn(trimmed)
    }

    fun analyze(
        chapterTitle: String,
        cleanedBody: String,
        keptLines: List<String> = emptyList(),
        keptLineOffsets: List<Int> = emptyList(),
        castProfile: V8BookCastProfile? = null,
        worldFingerprint: V8WorldFingerprint? = null,
        salientProfile: V8SalientNgramProfile? = null,
        semanticSpace: V8SemanticSpace? = null,
        peerMedianLength: Int? = null
    ): V8FragmentSoupResult {
        if (cleanedBody.length < MIN_BODY_CHARS) {
            return V8FragmentSoupResult(confirmed = false, suspect = false, reasonSummary = "too_short")
        }

        val (lines, offsets) = if (keptLines.isNotEmpty() && keptLines.size == keptLineOffsets.size) {
            keptLines to keptLineOffsets
        } else {
            extractKeptLines(cleanedBody)
        }
        if (lines.size < MIN_TOTAL_LINES) {
            return V8FragmentSoupResult(confirmed = false, suspect = false, reasonSummary = "too_few_lines")
        }

        val isPaginated = isPaginatedOrPartTitle(chapterTitle)
        val hardBreakIdx = findHardBreakLineIndex(lines, offsets, cleanedBody.length)
        val hardBreakOffset = hardBreakIdx?.let { idx -> offsets.getOrNull(idx + 1) }

        val lengthCliffRatio = if (!isPaginated && peerMedianLength != null && peerMedianLength >= CLIFF_MIN_REF_MEDIAN_CHARS) {
            cleanedBody.length.toDouble() / peerMedianLength.toDouble()
        } else {
            1.0
        }
        val ownCastNames = castProfile?.members?.mapTo(HashSet(castProfile.members.size * 2)) { it.name }.orEmpty()

        // Candidate start line indices:
        // (1) immediately after hard break, (2) prefix-skipped starts (>= 220 / >= 360 chars) for VIP previews ending on '。',
        // (3) start=0 for whole-chapter soup, (4) late-tail window (~1200 CJK chars) on long chapters so Poisson stats stay unsaturated,
        // (5) ultra-late-tail window (8..10 paragraphs) on extra-long chapters (>= 3800 chars) ending in a short multi-book soup suffix.
        data class CandidateStartMeta(
            val splitOffset: Int?,
            val hardBreak: Boolean,
            val isLateTailSlice: Boolean = false,
            val isUltraLateTailSlice: Boolean = false
        )
        val candidateStarts = LinkedHashMap<Int, CandidateStartMeta>()
        if (hardBreakIdx != null && hardBreakOffset != null) {
            candidateStarts[hardBreakIdx + 1] = CandidateStartMeta(hardBreakOffset, hardBreak = true)
        }
        for (minOff in intArrayOf(220, 360)) {
            val idx = lines.indices.firstOrNull { lineIdx ->
                offsets[lineIdx] in minOff..MAX_HARD_BREAK_OFFSET &&
                    cleanedBody.length - offsets[lineIdx] >= MIN_TAIL_CHARS &&
                    lines.size - lineIdx >= MIN_TAIL_PARAGRAPHS
            }
            if (idx != null && idx !in candidateStarts) {
                candidateStarts[idx] = CandidateStartMeta(offsets[idx], hardBreak = (hardBreakIdx == idx - 1))
            }
        }
        if (0 !in candidateStarts) {
            candidateStarts[0] = CandidateStartMeta(null, hardBreak = (hardBreakOffset != null))
        }
        if (cleanedBody.length >= LATE_TAIL_MIN_BODY_CHARS) {
            var lateIdx = lines.size
            var keptCount = 0
            var cjkSum = 0
            var substantiveCount = 0
            while (lateIdx > 0 &&
                (keptCount < LATE_TAIL_TARGET_PARAGRAPHS ||
                    cjkSum < LATE_TAIL_MIN_CJK_CHARS ||
                    substantiveCount < LATE_TAIL_MIN_SUBSTANTIVE_PARAS)
            ) {
                lateIdx -= 1
                if (lines[lateIdx].length >= MIN_PARAGRAPH_CHARS) {
                    keptCount += 1
                    val cjk = countCjk(lines[lateIdx])
                    cjkSum += cjk
                    if (cjk >= LATE_TAIL_SUBSTANTIVE_LINE_CJK) {
                        substantiveCount += 1
                    }
                }
            }
            if (lateIdx > 0 &&
                offsets[lateIdx] > MAX_HARD_BREAK_OFFSET &&
                keptCount >= LATE_TAIL_MIN_PARAGRAPHS &&
                cjkSum >= LATE_TAIL_MIN_CJK_CHARS &&
                substantiveCount >= LATE_TAIL_MIN_SUBSTANTIVE_PARAS &&
                lateIdx !in candidateStarts
            ) {
                candidateStarts[lateIdx] = CandidateStartMeta(
                    splitOffset = offsets[lateIdx],
                    hardBreak = false,
                    isLateTailSlice = true
                )
            }
        }
        var ultraLateStartIdx: Int? = null
        if (cleanedBody.length >= ULTRA_LATE_TAIL_MIN_BODY_CHARS) {
            var ultraIdx = lines.size
            var keptCount = 0
            var cjkSum = 0
            var substantiveCount = 0
            while (ultraIdx > 0 &&
                keptCount < ULTRA_LATE_TAIL_MAX_PARAGRAPHS &&
                (keptCount < ULTRA_LATE_TAIL_MIN_PARAGRAPHS ||
                    cjkSum < ULTRA_LATE_TAIL_MIN_CJK_CHARS ||
                    substantiveCount < ULTRA_LATE_TAIL_MIN_SUBSTANTIVE_PARAS)
            ) {
                ultraIdx -= 1
                if (lines[ultraIdx].length >= MIN_PARAGRAPH_CHARS) {
                    keptCount += 1
                    val cjk = countCjk(lines[ultraIdx])
                    cjkSum += cjk
                    if (cjk >= LATE_TAIL_SUBSTANTIVE_LINE_CJK) {
                        substantiveCount += 1
                    }
                }
            }
            if (ultraIdx > 0 &&
                offsets[ultraIdx] > MAX_HARD_BREAK_OFFSET &&
                keptCount >= ULTRA_LATE_TAIL_MIN_PARAGRAPHS &&
                cjkSum >= ULTRA_LATE_TAIL_MIN_CJK_CHARS &&
                substantiveCount >= ULTRA_LATE_TAIL_MIN_SUBSTANTIVE_PARAS
            ) {
                ultraLateStartIdx = ultraIdx
            }
        }

        val evaluations = ArrayList<Pair<Boolean, V8FragmentSoupResult>>(candidateStarts.size + 1)
        for ((startIdx, meta) in candidateStarts) {
            evaluateSlice(
                lines = lines,
                startLineIndex = startIdx,
                splitOffset = meta.splitOffset,
                hardBreak = meta.hardBreak,
                isLateTailSlice = meta.isLateTailSlice,
                isUltraLateTailSlice = false,
                hardBreakOffset = hardBreakOffset,
                isPaginated = isPaginated,
                castProfile = castProfile,
                ownCastNames = ownCastNames,
                worldFingerprint = worldFingerprint,
                salientProfile = salientProfile,
                semanticSpace = semanticSpace,
                lengthCliffRatio = lengthCliffRatio
            )?.let { res -> evaluations.add(meta.isLateTailSlice to res) }
        }
        if (ultraLateStartIdx != null) {
            evaluateSlice(
                lines = lines,
                startLineIndex = ultraLateStartIdx,
                splitOffset = offsets[ultraLateStartIdx],
                hardBreak = false,
                isLateTailSlice = false,
                isUltraLateTailSlice = true,
                hardBreakOffset = hardBreakOffset,
                isPaginated = isPaginated,
                castProfile = castProfile,
                ownCastNames = ownCastNames,
                worldFingerprint = worldFingerprint,
                salientProfile = salientProfile,
                semanticSpace = semanticSpace,
                lengthCliffRatio = lengthCliffRatio
            )?.let { res -> evaluations.add(true to res) }
        }

        if (evaluations.isEmpty()) {
            return V8FragmentSoupResult(
                confirmed = false,
                suspect = false,
                hardBreak = hardBreakOffset != null,
                hardBreakOffset = hardBreakOffset,
                lengthCliffRatio = lengthCliffRatio,
                reasonSummary = "insufficient_tail_paragraphs"
            )
        }

        evaluations.firstOrNull { (_, res) -> res.confirmed }?.second?.let { return it }
        evaluations.firstOrNull { (_, res) -> res.suspect }?.second?.let { return it }
        val nonLateEvaluations = evaluations.filter { (isLate, _) -> !isLate }.ifEmpty { evaluations }
        return nonLateEvaluations.maxByOrNull { (_, r) ->
            (if (r.hardBreak) 0.15 else 0.0) + (1.0 - r.tailRepeatRatio) + r.adjJumpRatio
        }!!.second
    }

    fun quickSoupRisk(
        chapterTitle: String,
        rawOrCleanedText: String,
        castProfile: V8BookCastProfile? = null,
        worldFingerprint: V8WorldFingerprint? = null,
        peerMedianLength: Int? = null
    ): V8FragmentSoupResult {
        val (lines, offsets) = extractKeptLines(rawOrCleanedText)
        val joined = lines.joinToString("")
        return analyze(
            chapterTitle = chapterTitle,
            cleanedBody = joined,
            keptLines = lines,
            keptLineOffsets = offsets,
            castProfile = castProfile,
            worldFingerprint = worldFingerprint,
            salientProfile = null,
            semanticSpace = null,
            peerMedianLength = peerMedianLength
        )
    }

    private fun selectStatLines(
        tailLines: List<String>,
        fromEnd: Boolean,
        maxCjkChars: Int,
        minLines: Int
    ): List<String> {
        val totalCjk = tailLines.sumOf { countCjk(it) }
        if (totalCjk <= maxCjkChars || tailLines.size <= minLines) return tailLines
        return if (fromEnd) {
            var cjkSum = 0
            var start = tailLines.size
            for (i in tailLines.indices.reversed()) {
                val cjk = countCjk(tailLines[i])
                val countAfter = tailLines.size - i
                if (countAfter > minLines && cjkSum + cjk > maxCjkChars) break
                cjkSum += cjk
                start = i
            }
            tailLines.subList(start, tailLines.size)
        } else {
            var cjkSum = 0
            var end = 0
            for (i in tailLines.indices) {
                val cjk = countCjk(tailLines[i])
                if (i >= minLines && cjkSum + cjk > maxCjkChars) break
                cjkSum += cjk
                end = i + 1
            }
            tailLines.subList(0, end.coerceAtLeast(minOf(tailLines.size, minLines)))
        }
    }

    private data class SliceCoherenceMetrics(
        val text: String,
        val tailCjkChars: Int,
        val substantiveParaCount: Int,
        val tailRepeatRatio: Double,
        val tailRepeat3Ratio: Double,
        val maxBigramParaRatio: Double,
        val adjPairs: Int,
        val adjJumpRatio: Double,
        val tailOwnCastScore: Double,
        val tailProtagHits: Int,
        val ownCastParaCount: Int,
        val tailOwnWorldHits: Int,
        val tailOwnWorldScore: Double,
        val tailSalient: V8SalientScore,
        val distinctForeignNames: Int,
        val foreignNamesPer1k: Double,
        val singletonNameRatio: Double,
        val multiParaForeignNames: Int,
        val maxForeignNameParaCount: Int,
        val hasDisjointForeignNames: Boolean
    )

    private fun measureSliceMetrics(
        statLines: List<String>,
        castProfile: V8BookCastProfile?,
        ownCastNames: Set<String>,
        worldFingerprint: V8WorldFingerprint?,
        salientProfile: V8SalientNgramProfile?,
        prejoinedText: String? = null
    ): SliceCoherenceMetrics {
        val statText = prejoinedText ?: statLines.joinToString("")
        val tailMatch = if (castProfile != null && castProfile.reliable) castProfile.match(statText) else null
        val tailOwnCastScore = tailMatch?.ownScore ?: 0.0
        val tailProtagHits = tailMatch?.protagonistHits ?: 0
        val ownCastParaCount = if (castProfile != null && castProfile.reliable) {
            statLines.count { line -> castProfile.hasAnyOwnMember(line) }
        } else {
            0
        }
        val tailWorld = worldFingerprint?.match(statText)
        val tailOwnWorldHits = tailWorld?.ownWorldHits ?: 0
        val tailOwnWorldScore = tailWorld?.ownWorldScore ?: 0.0
        val tailSalient = if (salientProfile != null && salientProfile.reliable) {
            salientProfile.score(statText)
        } else {
            V8SalientScore(0.0, 0.0)
        }

        // Paragraph-level CJK bigram coherence distribution (multi-book 1-sentence soup vs connected prose)
        val paraBigramSets = ArrayList<Set<String>>(statLines.size)
        val bigramParaCount = HashMap<String, Int>(statLines.size * 12)
        statLines.forEach { para ->
            val bgs = extractCjkBigrams(para)
            paraBigramSets.add(bgs)
            bgs.forEach { bg -> bigramParaCount[bg] = (bigramParaCount[bg] ?: 0) + 1 }
        }
        val totalDistinctBigrams = bigramParaCount.size
        val rep2 = bigramParaCount.values.count { cnt -> cnt >= 2 }
        val rep3 = bigramParaCount.values.count { cnt -> cnt >= 3 }
        val maxParaFreq = bigramParaCount.values.maxOrNull() ?: 0
        val tailRepeatRatio = if (totalDistinctBigrams == 0) 1.0 else rep2.toDouble() / totalDistinctBigrams.toDouble()
        val tailRepeat3Ratio = if (totalDistinctBigrams == 0) 1.0 else rep3.toDouble() / totalDistinctBigrams.toDouble()
        val maxBigramParaRatio = maxParaFreq.toDouble() / statLines.size.toDouble()

        var adjPairs = 0
        var adjJumps = 0
        for (i in 0 until statLines.lastIndex) {
            if (statLines[i].length >= MIN_PAIR_LINE_CHARS && statLines[i + 1].length >= MIN_PAIR_LINE_CHARS) {
                adjPairs += 1
                val left = paraBigramSets[i]
                val right = paraBigramSets[i + 1]
                if (left.isEmpty() || right.isEmpty() || left.none { it in right }) {
                    adjJumps += 1
                }
            }
        }
        val adjJumpRatio = if (adjPairs < MIN_ADJ_PAIRS) 0.0 else adjJumps.toDouble() / adjPairs.toDouble()

        // Optional verb-framed name consistency safeguard (coherent side-POV dialogue chapters)
        val paraCountByForeignName = HashMap<String, Int>()
        var tailCjkChars = 0
        var substantiveParaCount = 0
        statLines.forEach { para ->
            val cjk = countCjk(para)
            tailCjkChars += cjk
            if (cjk >= LATE_TAIL_SUBSTANTIVE_LINE_CJK) substantiveParaCount += 1
            V8BookCastProfile.extractCandidateNamesForCrossSource(para).forEach { name ->
                if (name !in ownCastNames) {
                    paraCountByForeignName[name] = (paraCountByForeignName[name] ?: 0) + 1
                }
            }
        }
        val distinctForeignNames = paraCountByForeignName.size
        val foreignNamesPer1k = distinctForeignNames * 1000.0 / tailCjkChars.coerceAtLeast(1)
        val singletonForeignNames = paraCountByForeignName.values.count { it == 1 }
        val multiParaForeignNames = paraCountByForeignName.values.count { it >= 2 }
        val maxForeignNameParaCount = paraCountByForeignName.values.maxOrNull() ?: 0
        val singletonNameRatio = if (distinctForeignNames == 0) 0.0 else singletonForeignNames.toDouble() / distinctForeignNames.toDouble()
        val hasDisjointForeignNames = distinctForeignNames >= 3 && singletonNameRatio >= 0.75

        return SliceCoherenceMetrics(
            text = statText,
            tailCjkChars = tailCjkChars,
            substantiveParaCount = substantiveParaCount,
            tailRepeatRatio = tailRepeatRatio,
            tailRepeat3Ratio = tailRepeat3Ratio,
            maxBigramParaRatio = maxBigramParaRatio,
            adjPairs = adjPairs,
            adjJumpRatio = adjJumpRatio,
            tailOwnCastScore = tailOwnCastScore,
            tailProtagHits = tailProtagHits,
            ownCastParaCount = ownCastParaCount,
            tailOwnWorldHits = tailOwnWorldHits,
            tailOwnWorldScore = tailOwnWorldScore,
            tailSalient = tailSalient,
            distinctForeignNames = distinctForeignNames,
            foreignNamesPer1k = foreignNamesPer1k,
            singletonNameRatio = singletonNameRatio,
            multiParaForeignNames = multiParaForeignNames,
            maxForeignNameParaCount = maxForeignNameParaCount,
            hasDisjointForeignNames = hasDisjointForeignNames
        )
    }

    private fun evaluateSlice(
        lines: List<String>,
        startLineIndex: Int,
        splitOffset: Int?,
        hardBreak: Boolean,
        isLateTailSlice: Boolean,
        isUltraLateTailSlice: Boolean,
        hardBreakOffset: Int?,
        isPaginated: Boolean,
        castProfile: V8BookCastProfile?,
        ownCastNames: Set<String>,
        worldFingerprint: V8WorldFingerprint?,
        salientProfile: V8SalientNgramProfile?,
        semanticSpace: V8SemanticSpace?,
        lengthCliffRatio: Double
    ): V8FragmentSoupResult? {
        if (startLineIndex !in lines.indices) return null
        val tailLines = lines.subList(startLineIndex, lines.size).filter { line -> line.length >= MIN_PARAGRAPH_CHARS }
        val minRequiredParas = if (isUltraLateTailSlice) ULTRA_LATE_TAIL_MIN_PARAGRAPHS else MIN_TAIL_PARAGRAPHS
        val minRequiredChars = if (isUltraLateTailSlice) ULTRA_LATE_TAIL_MIN_CJK_CHARS else MIN_TAIL_CHARS
        if (tailLines.size < minRequiredParas) return null

        val tailText = tailLines.joinToString("")
        if (tailText.length < minRequiredChars) return null

        val statLines = if (isLateTailSlice) {
            selectStatLines(
                tailLines = tailLines,
                fromEnd = true,
                maxCjkChars = STAT_BUDGET_CJK_MAX,
                minLines = LATE_TAIL_MIN_PARAGRAPHS
            )
        } else {
            tailLines
        }
        val m = measureSliceMetrics(
            statLines = statLines,
            castProfile = castProfile,
            ownCastNames = ownCastNames,
            worldFingerprint = worldFingerprint,
            salientProfile = salientProfile,
            prejoinedText = if (statLines.size == tailLines.size) tailText else null
        )
        val statText = m.text
        val tailOwnCastScore = m.tailOwnCastScore
        val tailProtagHits = m.tailProtagHits
        val ownCastParaCount = m.ownCastParaCount
        val tailOwnWorldHits = m.tailOwnWorldHits
        val tailOwnWorldScore = m.tailOwnWorldScore
        val tailSalient = m.tailSalient
        val tailRepeatRatio = m.tailRepeatRatio
        val tailRepeat3Ratio = m.tailRepeat3Ratio
        val maxBigramParaRatio = m.maxBigramParaRatio
        val adjPairs = m.adjPairs
        val adjJumpRatio = m.adjJumpRatio
        val distinctForeignNames = m.distinctForeignNames
        val foreignNamesPer1k = m.foreignNamesPer1k
        val singletonNameRatio = m.singletonNameRatio
        val multiParaForeignNames = m.multiParaForeignNames
        val maxForeignNameParaCount = m.maxForeignNameParaCount
        val hasDisjointForeignNames = m.hasDisjointForeignNames

        val ultraLowEntropyCliffSoup = tailRepeatRatio <= 0.038 &&
            tailRepeat3Ratio <= 0.007 &&
            maxBigramParaRatio <= 0.28 &&
            adjJumpRatio >= 0.66
        val ultraLowEntropyLateTailSoup = tailRepeatRatio <= 0.036 &&
            tailRepeat3Ratio <= 0.006 &&
            maxBigramParaRatio <= 0.24 &&
            adjJumpRatio >= 0.78

        val extremeSingleHitCastOverride = !isLateTailSlice &&
            statLines.size >= 12 &&
            tailRepeatRatio <= 0.052 &&
            tailRepeat3Ratio <= 0.010 &&
            adjJumpRatio >= 0.65 &&
            ownCastParaCount <= 1 &&
            multiParaForeignNames <= 1 &&
            (hardBreak || (!isPaginated && lengthCliffRatio <= CLIFF_RATIO_MAX) || hasDisjointForeignNames || ultraLowEntropyCliffSoup) &&
            (tailProtagHits == 0 || (statLines.size >= 14 && (hasDisjointForeignNames || ultraLowEntropyCliffSoup) && (hardBreak || (!isPaginated && lengthCliffRatio <= CLIFF_RATIO_MAX))))

        val lateTailSingleHitCastOverride = isLateTailSlice &&
            statLines.size >= LATE_TAIL_MIN_PARAGRAPHS &&
            adjPairs >= 10 &&
            m.tailCjkChars >= LATE_TAIL_MIN_CJK_CHARS &&
            m.substantiveParaCount >= LATE_TAIL_MIN_SUBSTANTIVE_PARAS &&
            tailRepeatRatio <= 0.048 &&
            tailRepeat3Ratio <= 0.009 &&
            maxBigramParaRatio <= 0.26 &&
            adjJumpRatio >= 0.72 &&
            ownCastParaCount <= 1 &&
            multiParaForeignNames <= 1 &&
            (hasDisjointForeignNames || ultraLowEntropyLateTailSoup)

        // Anti-saturation check on mid/long cliff/hard-break slices (> 1,200 CJK chars) where Birthday Paradox masks soup.
        val hasCliffOrBreak = hardBreak || (!isPaginated && lengthCliffRatio <= CLIFF_RATIO_MAX)
        val fullSalientSafeguarded = salientProfile != null &&
            salientProfile.reliable &&
            tailSalient.ratio >= 0.48 &&
            tailSalient.rawCos >= 0.14
        val budgetCliffSoupConfirmed = if (
            !isLateTailSlice &&
            hasCliffOrBreak &&
            m.tailCjkChars > STAT_BUDGET_CJK_MAX &&
            !fullSalientSafeguarded
        ) {
            val budgetLines = selectStatLines(
                tailLines = tailLines,
                fromEnd = false,
                maxCjkChars = STAT_BUDGET_CJK_MAX,
                minLines = 14
            )
            if (budgetLines.size >= 14) {
                val bm = measureSliceMetrics(
                    statLines = budgetLines,
                    castProfile = castProfile,
                    ownCastNames = ownCastNames,
                    worldFingerprint = worldFingerprint,
                    salientProfile = salientProfile
                )
                val budgetSalientSafeguarded = salientProfile != null &&
                    salientProfile.reliable &&
                    bm.tailSalient.ratio >= 0.48 &&
                    bm.tailSalient.rawCos >= 0.14
                val budgetUltraLowEntropy = bm.tailRepeatRatio <= 0.038 &&
                    bm.tailRepeat3Ratio <= 0.007 &&
                    bm.maxBigramParaRatio <= 0.28 &&
                    bm.adjJumpRatio >= 0.66
                bm.adjPairs >= 10 &&
                    bm.tailRepeatRatio <= 0.052 &&
                    bm.tailRepeat3Ratio <= 0.010 &&
                    bm.maxBigramParaRatio <= 0.26 &&
                    bm.adjJumpRatio >= 0.65 &&
                    bm.ownCastParaCount <= 1 &&
                    bm.multiParaForeignNames <= 1 &&
                    bm.tailOwnWorldHits <= 1 &&
                    (bm.hasDisjointForeignNames || budgetUltraLowEntropy) &&
                    !budgetSalientSafeguarded
            } else {
                false
            }
        } else {
            false
        }

        // Own cast continuity safeguard (unless extreme single-paragraph coincidental cast hit in fragmented soup)
        if (castProfile != null &&
            castProfile.reliable &&
            (tailProtagHits >= 1 || tailOwnCastScore >= SAFE_TAIL_OWN_CAST) &&
            !extremeSingleHitCastOverride &&
            !lateTailSingleHitCastOverride &&
            !budgetCliffSoupConfirmed
        ) {
            return V8FragmentSoupResult(
                confirmed = false,
                suspect = false,
                splitOffset = splitOffset,
                hardBreak = hardBreak,
                hardBreakOffset = hardBreakOffset,
                tailRepeatRatio = tailRepeatRatio,
                tailRepeat3Ratio = tailRepeat3Ratio,
                maxBigramParaRatio = maxBigramParaRatio,
                adjJumpRatio = adjJumpRatio,
                distinctForeignNames = distinctForeignNames,
                foreignNamesPer1k = foreignNamesPer1k,
                singletonNameRatio = singletonNameRatio,
                tailOwnCastScore = tailOwnCastScore,
                tailOwnWorldHits = tailOwnWorldHits,
                lengthCliffRatio = lengthCliffRatio,
                maxForeignNameParaCount = maxForeignNameParaCount,
                reasonSummary = "own_cast_continuity"
            )
        }
        if (salientProfile != null && salientProfile.reliable && tailSalient.ratio >= 0.48 && tailSalient.rawCos >= 0.14) {
            if (!budgetCliffSoupConfirmed) {
                return V8FragmentSoupResult(
                    confirmed = false,
                    suspect = false,
                    splitOffset = splitOffset,
                    hardBreak = hardBreak,
                    hardBreakOffset = hardBreakOffset,
                    tailRepeatRatio = tailRepeatRatio,
                    tailRepeat3Ratio = tailRepeat3Ratio,
                    maxBigramParaRatio = maxBigramParaRatio,
                    adjJumpRatio = adjJumpRatio,
                    distinctForeignNames = distinctForeignNames,
                    foreignNamesPer1k = foreignNamesPer1k,
                    singletonNameRatio = singletonNameRatio,
                    tailOwnCastScore = tailOwnCastScore,
                    tailOwnWorldHits = tailOwnWorldHits,
                    lengthCliffRatio = lengthCliffRatio,
                    maxForeignNameParaCount = maxForeignNameParaCount,
                    reasonSummary = "own_salient_continuity"
                )
            }
        }

        if (multiParaForeignNames >= 3 && singletonNameRatio < 0.72 && !budgetCliffSoupConfirmed) {
            return V8FragmentSoupResult(
                confirmed = false,
                suspect = false,
                splitOffset = splitOffset,
                hardBreak = hardBreak,
                hardBreakOffset = hardBreakOffset,
                tailRepeatRatio = tailRepeatRatio,
                tailRepeat3Ratio = tailRepeat3Ratio,
                maxBigramParaRatio = maxBigramParaRatio,
                adjJumpRatio = adjJumpRatio,
                distinctForeignNames = distinctForeignNames,
                foreignNamesPer1k = foreignNamesPer1k,
                singletonNameRatio = singletonNameRatio,
                tailOwnCastScore = tailOwnCastScore,
                tailOwnWorldHits = tailOwnWorldHits,
                lengthCliffRatio = lengthCliffRatio,
                maxForeignNameParaCount = maxForeignNameParaCount,
                reasonSummary = "coherent_side_pov_cast"
            )
        }

        // Under extreme Poisson incoherence, require strong world continuity so 2 coincidental genre words cannot shield soup
        val extremeIncoherence = statLines.size >= 12 &&
            tailRepeatRatio <= 0.058 &&
            tailRepeat3Ratio <= 0.014 &&
            maxBigramParaRatio <= 0.26 &&
            adjJumpRatio >= 0.65
        val worldSafeguarded = if (extremeIncoherence) {
            tailOwnWorldHits >= 4 && tailOwnWorldScore >= 5.0
        } else {
            tailOwnWorldHits >= 2 && tailOwnWorldScore >= SAFE_TAIL_OWN_WORLD_SCORE
        }
        if (worldSafeguarded && !budgetCliffSoupConfirmed) {
            return V8FragmentSoupResult(
                confirmed = false,
                suspect = false,
                splitOffset = splitOffset,
                hardBreak = hardBreak,
                hardBreakOffset = hardBreakOffset,
                tailRepeatRatio = tailRepeatRatio,
                tailRepeat3Ratio = tailRepeat3Ratio,
                maxBigramParaRatio = maxBigramParaRatio,
                adjJumpRatio = adjJumpRatio,
                tailOwnCastScore = tailOwnCastScore,
                tailOwnWorldHits = tailOwnWorldHits,
                lengthCliffRatio = lengthCliffRatio,
                reasonSummary = "own_world_continuity"
            )
        }

        val abruptEnding = isAbruptEndingLine(lines.last())
        val refAdjMedian = semanticSpace?.referenceAdjacentWindowCosineMedian()
        val intraWindowRefDrop = if (
            semanticSpace != null &&
            refAdjMedian != null &&
            tailRepeatRatio <= TIEBREAK_PREFILTER_REPEAT_MAX &&
            adjJumpRatio >= TIEBREAK_PREFILTER_JUMP_MIN &&
            tailOwnCastScore < SAFE_TAIL_OWN_CAST
        ) {
            val tailVectors = semanticSpace.segmentVectors(statText.take(2_400))
            val tailAdjMedian = semanticSpace.adjacentWindowCosineMedian(tailVectors)
            if (tailAdjMedian != null) refAdjMedian - tailAdjMedian else 0.0
        } else {
            0.0
        }

        if (isUltraLateTailSlice) {
            val ultraLateConfirmed = statLines.size >= ULTRA_LATE_TAIL_MIN_PARAGRAPHS &&
                adjPairs >= ULTRA_LATE_TAIL_MIN_ADJ_PAIRS &&
                m.tailCjkChars >= ULTRA_LATE_TAIL_MIN_CJK_CHARS &&
                ownCastParaCount == 0 &&
                tailOwnCastScore == 0.0 &&
                tailOwnWorldHits == 0 &&
                multiParaForeignNames == 0 &&
                distinctForeignNames >= ULTRA_LATE_TAIL_MIN_FOREIGN_NAMES &&
                singletonNameRatio >= 0.85 &&
                tailRepeatRatio <= 0.045 &&
                tailRepeat3Ratio <= 0.008 &&
                maxBigramParaRatio <= 0.25 &&
                adjJumpRatio >= 0.78 &&
                (tailSalient.rawCos < 0.14 || tailSalient.ratio < 0.45)
            return V8FragmentSoupResult(
                confirmed = ultraLateConfirmed,
                suspect = false,
                splitOffset = splitOffset,
                hardBreak = false,
                hardBreakOffset = hardBreakOffset,
                tailRepeatRatio = tailRepeatRatio,
                tailRepeat3Ratio = tailRepeat3Ratio,
                maxBigramParaRatio = maxBigramParaRatio,
                adjJumpRatio = adjJumpRatio,
                distinctForeignNames = distinctForeignNames,
                foreignNamesPer1k = foreignNamesPer1k,
                singletonNameRatio = singletonNameRatio,
                tailOwnCastScore = tailOwnCastScore,
                tailOwnWorldHits = tailOwnWorldHits,
                lengthCliffRatio = lengthCliffRatio,
                intraWindowRefDrop = intraWindowRefDrop,
                abruptEnding = abruptEnding,
                maxForeignNameParaCount = maxForeignNameParaCount,
                reasonSummary = if (ultraLateConfirmed) "soup_ultra_late_tail_incoherent" else "clean"
            )
        }

        if (isLateTailSlice) {
            val lateTailConfirmed = statLines.size >= LATE_TAIL_MIN_PARAGRAPHS &&
                adjPairs >= 10 &&
                m.tailCjkChars >= LATE_TAIL_MIN_CJK_CHARS &&
                m.substantiveParaCount >= LATE_TAIL_MIN_SUBSTANTIVE_PARAS &&
                tailRepeatRatio <= 0.048 &&
                tailRepeat3Ratio <= 0.009 &&
                maxBigramParaRatio <= 0.26 &&
                adjJumpRatio >= 0.72 &&
                ownCastParaCount <= 1 &&
                multiParaForeignNames <= 1 &&
                tailOwnWorldHits <= 1 &&
                (hasDisjointForeignNames || ultraLowEntropyLateTailSoup) &&
                (tailSalient.rawCos < 0.14 || tailSalient.ratio < 0.45)
            return V8FragmentSoupResult(
                confirmed = lateTailConfirmed,
                suspect = false,
                splitOffset = splitOffset,
                hardBreak = false,
                hardBreakOffset = hardBreakOffset,
                tailRepeatRatio = tailRepeatRatio,
                tailRepeat3Ratio = tailRepeat3Ratio,
                maxBigramParaRatio = maxBigramParaRatio,
                adjJumpRatio = adjJumpRatio,
                distinctForeignNames = distinctForeignNames,
                foreignNamesPer1k = foreignNamesPer1k,
                singletonNameRatio = singletonNameRatio,
                tailOwnCastScore = tailOwnCastScore,
                tailOwnWorldHits = tailOwnWorldHits,
                lengthCliffRatio = lengthCliffRatio,
                intraWindowRefDrop = intraWindowRefDrop,
                abruptEnding = abruptEnding,
                maxForeignNameParaCount = maxForeignNameParaCount,
                reasonSummary = if (lateTailConfirmed) "soup_late_tail_incoherent" else "clean"
            )
        }

        val lowOwnTail = tailOwnCastScore < MAX_SOUP_TAIL_OWN_CAST || extremeSingleHitCastOverride
        val strongPrior = hardBreak || (!isPaginated && lengthCliffRatio <= CLIFF_RATIO_MAX) || abruptEnding
        val effectivePathBMaxParaRatio = if (strongPrior && tailRepeatRatio <= 0.052 && tailRepeat3Ratio <= 0.010 && adjJumpRatio >= 0.62) 0.33 else 0.28

        // Path A: Strict Poisson multi-paragraph sentence-soup convergence (works on ~1170, ~1950-2200, and whole-chapter soup)
        val pathAConfirmed = lowOwnTail &&
            statLines.size >= 12 &&
            tailRepeatRatio <= 0.064 &&
            tailRepeat3Ratio <= 0.016 &&
            maxBigramParaRatio <= 0.28 &&
            adjJumpRatio >= 0.60

        // Path B: Hard-break / length-cliff / abrupt-ending assisted soup
        val pathBConfirmed = lowOwnTail &&
            strongPrior &&
            statLines.size >= 12 &&
            tailRepeatRatio <= 0.072 &&
            tailRepeat3Ratio <= 0.018 &&
            maxBigramParaRatio <= effectivePathBMaxParaRatio &&
            adjJumpRatio >= 0.50 &&
            tailOwnWorldHits <= 1

        // Path C: Semantic intra-chapter adjacent-window coherence drop tiebreaker
        val pathCConfirmed = lowOwnTail &&
            statLines.size >= 12 &&
            tailRepeatRatio <= 0.082 &&
            tailRepeat3Ratio <= 0.020 &&
            maxBigramParaRatio <= 0.28 &&
            adjJumpRatio >= 0.48 &&
            tailOwnCastScore == 0.0 &&
            tailOwnWorldHits <= 1 &&
            intraWindowRefDrop >= 0.035

        val confirmed = pathAConfirmed || pathBConfirmed || pathCConfirmed || budgetCliffSoupConfirmed
        val suspect = !confirmed &&
            lowOwnTail &&
            statLines.size >= MIN_TAIL_PARAGRAPHS &&
            tailRepeatRatio <= 0.085 &&
            tailRepeat3Ratio <= 0.020 &&
            maxBigramParaRatio <= 0.30 &&
            adjJumpRatio >= 0.45

        val modeTag = when {
            pathAConfirmed -> "soup_poisson_incoherent"
            pathBConfirmed || budgetCliffSoupConfirmed -> "soup_cliff_break"
            pathCConfirmed -> "soup_semantic_drop"
            suspect -> "soup_suspect"
            else -> "clean"
        }
        return V8FragmentSoupResult(
            confirmed = confirmed,
            suspect = suspect,
            splitOffset = splitOffset,
            hardBreak = hardBreak,
            hardBreakOffset = hardBreakOffset,
            tailRepeatRatio = tailRepeatRatio,
            tailRepeat3Ratio = tailRepeat3Ratio,
            maxBigramParaRatio = maxBigramParaRatio,
            adjJumpRatio = adjJumpRatio,
            distinctForeignNames = distinctForeignNames,
            foreignNamesPer1k = foreignNamesPer1k,
            singletonNameRatio = singletonNameRatio,
            tailOwnCastScore = tailOwnCastScore,
            tailOwnWorldHits = tailOwnWorldHits,
            lengthCliffRatio = lengthCliffRatio,
            intraWindowRefDrop = intraWindowRefDrop,
            abruptEnding = abruptEnding,
            maxForeignNameParaCount = maxForeignNameParaCount,
            reasonSummary = modeTag
        )
    }

    private fun findHardBreakLineIndex(
        lines: List<String>,
        offsets: List<Int>,
        totalLength: Int
    ): Int? {
        if (lines.size < MIN_TOTAL_LINES) return null
        var lastFound: Int? = null
        for (i in 0 until lines.lastIndex) {
            val nextOffset = offsets[i + 1]
            if (nextOffset < MIN_HARD_BREAK_OFFSET) continue
            if (nextOffset > MAX_HARD_BREAK_OFFSET) break
            if (totalLength - nextOffset < MIN_TAIL_CHARS) break
            if (lines.size - (i + 1) < MIN_TAIL_LINES_AFTER_BREAK) break
            if (isHardBreakLine(lines[i])) {
                lastFound = i
            }
        }
        return lastFound
    }

    private fun isHardBreakLine(rawLine: String): Boolean {
        val cleaned = TRAILING_INVISIBLE_REGEX.replace(rawLine, "")
            .replace(CHAPTER_END_TAG_REGEX, "")
            .trim()
        if (cleaned.isEmpty()) return false
        if (SCENE_DIVIDER_REGEX.matches(cleaned) || HEADING_LINE_REGEX.matches(cleaned)) return false
        if (TRAILING_WATERMARK_REGEX.matches(cleaned)) return false
        val lastChar = cleaned.last()
        return TERMINAL_PUNCT.none { it == lastChar }
    }

    internal fun isAbruptEndingLine(rawLine: String): Boolean {
        val cleaned = TRAILING_INVISIBLE_REGEX.replace(rawLine, "")
            .replace(CHAPTER_END_TAG_REGEX, "")
            .trim()
        if (cleaned.isEmpty()) return false
        if (TRAILING_WATERMARK_REGEX.matches(cleaned)) return false
        val lastChar = cleaned.last()
        return TERMINAL_PUNCT.none { it == lastChar }
    }

    private fun extractCjkBigrams(text: String): Set<String> {
        val out = HashSet<String>(text.length)
        var i = 0
        while (i + 1 < text.length) {
            val c1 = text[i]
            val c2 = text[i + 1]
            if (c1 in '\u4e00'..'\u9fff' && c2 in '\u4e00'..'\u9fff') {
                val bg = text.substring(i, i + 2)
                if (bg !in STOP_BIGRAMS) {
                    out.add(bg)
                }
            }
            i += 1
        }
        return out
    }

    private fun countCjk(text: String): Int {
        var count = 0
        for (i in text.indices) {
            if (text[i] in '\u4e00'..'\u9fff') count += 1
        }
        return count
    }

    private const val MIN_BODY_CHARS = 400
    private const val MIN_TOTAL_LINES = 10
    private const val MIN_HARD_BREAK_OFFSET = 40
    private const val MAX_HARD_BREAK_OFFSET = 720
    private const val MIN_TAIL_CHARS = 400
    private const val MIN_TAIL_LINES_AFTER_BREAK = 8
    private const val MIN_PARAGRAPH_CHARS = 6
    private const val MIN_TAIL_PARAGRAPHS = 12
    private const val MIN_PAIR_LINE_CHARS = 12
    private const val MIN_ADJ_PAIRS = 6
    private const val CLIFF_MIN_REF_MEDIAN_CHARS = 2_200
    private const val CLIFF_RATIO_MAX = 0.62
    private const val SAFE_TAIL_OWN_CAST = 2.2
    private const val MAX_SOUP_TAIL_OWN_CAST = 1.5
    private const val SAFE_TAIL_OWN_WORLD_SCORE = 2.5
    private const val TIEBREAK_PREFILTER_REPEAT_MAX = 0.115
    private const val TIEBREAK_PREFILTER_JUMP_MIN = 0.42
    private const val STAT_BUDGET_CJK_MAX = 1_200
    private const val LATE_TAIL_MIN_BODY_CHARS = 2_200
    private const val LATE_TAIL_TARGET_PARAGRAPHS = 16
    private const val LATE_TAIL_MIN_CJK_CHARS = 580
    private const val LATE_TAIL_MIN_SUBSTANTIVE_PARAS = 13
    private const val LATE_TAIL_SUBSTANTIVE_LINE_CJK = 18
    private const val LATE_TAIL_MIN_PARAGRAPHS = 14
    private const val ULTRA_LATE_TAIL_MIN_BODY_CHARS = 3_800
    private const val ULTRA_LATE_TAIL_MIN_PARAGRAPHS = 8
    private const val ULTRA_LATE_TAIL_MAX_PARAGRAPHS = 10
    private const val ULTRA_LATE_TAIL_MIN_CJK_CHARS = 320
    private const val ULTRA_LATE_TAIL_MIN_SUBSTANTIVE_PARAS = 6
    private const val ULTRA_LATE_TAIL_MIN_ADJ_PAIRS = 6
    private const val ULTRA_LATE_TAIL_MIN_FOREIGN_NAMES = 4
}
