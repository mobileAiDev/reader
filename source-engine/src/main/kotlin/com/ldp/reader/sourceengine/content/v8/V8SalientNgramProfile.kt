package com.ldp.reader.sourceengine.content.v8

import java.util.Arrays
import kotlin.math.sqrt

data class V8SalientScore(
    val rawCos: Double,
    val ratio: Double
)

data class V8SalientMidSpliceResult(
    val offset: Int,
    val prefixRatio: Double,
    val suffixRatio: Double,
    val prefixRawCos: Double,
    val suffixRawCos: Double,
    val selfCosine: Double,
    val drop: Double,
    val spatialCastTakeover: Boolean,
    val embeddedHeading: Boolean,
    val salientGate: Boolean,
    val foreignLeadScore: Double,
    val foreignLeadName: String?,
    val prefixOwnScore: Double,
    val suffixOwnScore: Double,
    val suffixZeroWithPrefixCast: Boolean,
    val suffixPersonFlip: Boolean
)

class V8SalientNgramProfile private constructor(
    private val fullWeights: IntDoubleMap,
    private val fullNorm: Double,
    val looMedian: Double,
    val referenceCount: Int,
    val cacheSignature: String
) {
    val reliable: Boolean
        get() = referenceCount >= 2 && fullNorm > 0.0

    fun score(text: String): V8SalientScore {
        return scoreSlice(text, 0, text.length)
    }

    fun scoreSlice(text: String, startOffset: Int, endOffset: Int): V8SalientScore {
        if (fullNorm <= 0.0) return V8SalientScore(0.0, 0.0)
        val lo = startOffset.coerceIn(0, text.length)
        val hi = endOffset.coerceIn(lo, text.length)
        if (hi - lo < 2) return V8SalientScore(0.0, 0.0)
        return scoreCounts(extractCounts(text, lo, hi, MAX_CHARS))
    }

    internal fun scoreCounts(counts: IntIntMap): V8SalientScore {
        if (fullNorm <= 0.0 || counts.size == 0) return V8SalientScore(0.0, 0.0)

        var candSumSq = 0.0
        var dot = 0.0
        counts.forEach { key, count ->
            val tf = count.toDouble()
            candSumSq += tf * tf
            val fw = fullWeights.getOrZero(key)
            if (fw > 0.0) {
                dot += tf * fw
            }
        }
        if (candSumSq <= 0.0 || dot <= 0.0) return V8SalientScore(0.0, 0.0)
        val rawCos = (dot / (sqrt(candSumSq) * fullNorm)).coerceIn(0.0, 1.0)
        val ratio = rawCos / maxOf(looMedian, LOO_DENOM_FLOOR)
        return V8SalientScore(rawCos = rawCos, ratio = ratio)
    }

    companion object {
        fun build(referenceTexts: List<String>): V8SalientNgramProfile {
            val extractedMaps = referenceTexts
                .map { text -> extractCounts(text, 0, text.length, MAX_CHARS) }
                .filter { counts -> counts.size >= MIN_CHAPTER_SALIENT_TYPES }
            val chapterMaps = deduplicateNearDuplicateMaps(
                maps = extractedMaps,
                minKeep = 2,
                similarityThreshold = NEAR_DUPLICATE_SIMILARITY_THRESHOLD
            )
            if (chapterMaps.size < 2) {
                return V8SalientNgramProfile(IntDoubleMap(4), 0.0, 0.0, chapterMaps.size, "empty")
            }

            val dfCounts = IntIntMap(2048)
            val pooledTf = IntIntMap(2048)
            chapterMaps.forEach { chMap ->
                chMap.forEach { key, count ->
                    dfCounts.add(key, 1)
                    pooledTf.add(key, count)
                }
            }

            val refCount = chapterMaps.size
            val fullWeights = IntDoubleMap(pooledTf.size * 2 + 8)
            var fullSumSq = 0.0
            pooledTf.forEach { key, ptf ->
                val df = dfCounts.getOrZero(key)
                val w = ptf.toDouble() * dfWeight(df, refCount)
                if (w > 0.0) {
                    fullWeights.put(key, w)
                    fullSumSq += w * w
                }
            }
            val fullNorm = sqrt(fullSumSq)
            if (fullNorm <= 0.0) {
                return V8SalientNgramProfile(fullWeights, 0.0, 0.0, chapterMaps.size, "empty")
            }

            val remRefCount = refCount - 1
            val looScores = DoubleArray(chapterMaps.size)
            for (idx in chapterMaps.indices) {
                val chMap = chapterMaps[idx]
                var candSumSq = 0.0
                var dotWithRest = 0.0
                var deltaRestSq = 0.0
                chMap.forEach { key, count ->
                    val tf = count.toDouble()
                    candSumSq += tf * tf
                    val totDf = dfCounts.getOrZero(key)
                    val oldFw = fullWeights.getOrZero(key)
                    val newRw = if (totDf <= 1) {
                        0.0
                    } else {
                        val remTf = pooledTf.getOrZero(key) - count
                        if (remTf <= 0) 0.0 else remTf.toDouble() * dfWeight(totDf - 1, remRefCount)
                    }
                    if (newRw > 0.0) {
                        dotWithRest += tf * newRw
                    }
                    if (refCount <= 5) {
                        deltaRestSq += (newRw * newRw - oldFw * oldFw)
                    }
                }
                val restSumSq = if (refCount <= 5) {
                    (fullSumSq + deltaRestSq).coerceAtLeast(0.0)
                } else {
                    var sumSq = 0.0
                    pooledTf.forEach { key, totalCount ->
                        val excludedCount = chMap.getOrZero(key)
                        val remTf = totalCount - excludedCount
                        if (remTf > 0) {
                            val remDf = dfCounts.getOrZero(key) - (if (excludedCount > 0) 1 else 0)
                            if (remDf > 0) {
                                val rw = remTf.toDouble() * dfWeight(remDf, remRefCount)
                                sumSq += rw * rw
                            }
                        }
                    }
                    sumSq
                }
                looScores[idx] = if (candSumSq > 0.0 && restSumSq > 0.0 && dotWithRest > 0.0) {
                    (dotWithRest / sqrt(candSumSq * restSumSq)).coerceIn(0.0, 1.0)
                } else {
                    0.0
                }
            }
            looScores.sort()
            val mid = looScores.size / 2
            val looMedian = if (looScores.size % 2 == 1) {
                looScores[mid]
            } else {
                0.5 * (looScores[mid - 1] + looScores[mid])
            }
            val signature = "sal:${chapterMaps.size}:${pooledTf.size}:${"%.4f".format(looMedian)}:${"%.3f".format(fullNorm)}"
            return V8SalientNgramProfile(
                fullWeights = fullWeights,
                fullNorm = fullNorm,
                looMedian = looMedian,
                referenceCount = chapterMaps.size,
                cacheSignature = signature
            )
        }

        fun deduplicateNearDuplicateTexts(
            texts: List<String>,
            minKeep: Int = 2,
            similarityThreshold: Double = NEAR_DUPLICATE_SIMILARITY_THRESHOLD,
            maxChars: Int = MAX_DEDUP_CHARS
        ): List<String> {
            if (texts.size <= minKeep || texts.size < 2) return texts
            val maps = texts.map { text -> extractCounts(text, 0, text.length, maxChars) }
            val norms = DoubleArray(maps.size) { i -> normOf(maps[i]) }
            val keptIndices = deduplicateIndices(maps, norms, similarityThreshold)
            if (keptIndices.size < minKeep) return texts
            return keptIndices.map { index -> texts[index] }
        }

        private fun deduplicateNearDuplicateMaps(
            maps: List<IntIntMap>,
            minKeep: Int,
            similarityThreshold: Double
        ): List<IntIntMap> {
            if (maps.size <= minKeep || maps.size < 2) return maps
            val norms = DoubleArray(maps.size) { i -> normOf(maps[i]) }
            val keptIndices = deduplicateIndices(maps, norms, similarityThreshold)
            if (keptIndices.size < minKeep) return maps
            return keptIndices.map { index -> maps[index] }
        }

        private fun deduplicateIndices(
            maps: List<IntIntMap>,
            norms: DoubleArray,
            similarityThreshold: Double
        ): List<Int> {
            val kept = ArrayList<Int>(maps.size)
            for (i in maps.indices) {
                val map = maps[i]
                val norm = norms[i]
                val isDuplicate = norm > 0.0 && kept.any { prevIdx ->
                    cosineMaps(map, norm, maps[prevIdx], norms[prevIdx]) >= similarityThreshold
                }
                if (!isDuplicate) {
                    kept.add(i)
                }
            }
            return kept
        }

        fun maxPairwiseCosines(texts: List<String>): DoubleArray {
            val n = texts.size
            val out = DoubleArray(n)
            if (n < 2) return out
            val maps = Array(n) { i -> extractCounts(texts[i], 0, texts[i].length, MAX_CHARS) }
            val norms = DoubleArray(n) { i -> normOf(maps[i]) }
            for (i in 0 until n) {
                var best = 0.0
                for (j in 0 until n) {
                    if (i == j) continue
                    val cos = cosineMaps(maps[i], norms[i], maps[j], norms[j])
                    if (cos > best) best = cos
                }
                out[i] = best
            }
            return out
        }

        fun selfCosine(text: String, splitOffset: Int): Double {
            val offset = splitOffset.coerceIn(0, text.length)
            if (offset < 2 || text.length - offset < 2) return 0.0
            val left = extractCounts(text, 0, offset, MAX_CHARS)
            val right = extractCounts(text, offset, text.length, MAX_CHARS)
            return cosineMaps(left, normOf(left), right, normOf(right))
        }

        fun scanMidChapterSplice(
            text: String,
            salientProfile: V8SalientNgramProfile,
            castProfile: V8BookCastProfile,
            embeddedHeadingOffsets: List<Int> = emptyList(),
            minPrefixChars: Int = DEFAULT_MIN_PREFIX_CHARS,
            minSuffixChars: Int = DEFAULT_MIN_SUFFIX_CHARS
        ): V8SalientMidSpliceResult? {
            if (!salientProfile.reliable || text.length < minPrefixChars + minSuffixChars) return null
            val maxCut = text.length - minSuffixChars
            if (maxCut < minPrefixChars) return null

            val embeddedSet = embeddedHeadingOffsets
                .filter { offset -> offset in EMBEDDED_MIN_PREFIX_CHARS..(text.length - EMBEDDED_MIN_SUFFIX_CHARS) }
                .toSet()
            val lastOwnOffset = if (castProfile.reliable) {
                castProfile.lastOwnCastEndOffset(text)
                    ?.takeIf { offset -> offset in minPrefixChars..maxCut }
            } else {
                null
            }

            val candidates = LinkedHashSet<Int>()
            embeddedSet.forEach(candidates::add)
            if (lastOwnOffset != null) candidates.add(lastOwnOffset)
            val span = maxCut - minPrefixChars
            val stride = maxOf(GRID_STRIDE_CHARS, span / MAX_GRID_OFFSETS)
            var cursor = minPrefixChars
            while (cursor <= maxCut) {
                candidates.add(cursor)
                cursor += stride
            }

            var best: V8SalientMidSpliceResult? = null
            var bestPriority = Double.NEGATIVE_INFINITY

            candidates.forEach { offset ->
                val isEmbedded = offset in embeddedSet
                val isLastOwn = (offset == lastOwnOffset) && castProfile.reliable
                val leftMap = extractCounts(text, 0, offset, MAX_CHARS)
                val rightMap = extractCounts(text, offset, text.length, MAX_CHARS)
                val prefixScore = salientProfile.scoreCounts(leftMap)
                val suffixScore = salientProfile.scoreCounts(rightMap)
                val drop = prefixScore.ratio - suffixScore.ratio
                val selfCos = cosineMaps(leftMap, normOf(leftMap), rightMap, normOf(rightMap))
                val suffixLen = text.length - offset

                val looseSalientGate = offset >= SALIENT_GATE_MIN_PREFIX_CHARS &&
                    suffixLen >= minSuffixChars &&
                    suffixLen * 100 >= text.length * SALIENT_GATE_MIN_SUFFIX_PERCENT &&
                    prefixScore.ratio >= SALIENT_GATE_MIN_PREFIX_RATIO &&
                    suffixScore.ratio <= SALIENT_GATE_MAX_SUFFIX_RATIO &&
                    suffixScore.rawCos <= SALIENT_GATE_MAX_SUFFIX_RAW_COSINE &&
                    (drop >= SALIENT_GATE_MIN_DROP ||
                        (suffixScore.ratio <= SALIENT_GATE_MAX_SUFFIX_RATIO && selfCos <= SALIENT_GATE_MAX_SELF_COS)) &&
                    selfCos <= SALIENT_GATE_MAX_SELF_COS

                val needCastCheck = castProfile.reliable && (isLastOwn || isEmbedded || looseSalientGate)
                if (!isEmbedded && !looseSalientGate && !isLastOwn) {
                    return@forEach
                }

                val prefixText = text.substring(0, offset)
                val suffixText = text.substring(offset)
                val suffixCast = if (needCastCheck) castProfile.match(suffixText) else null
                val prefixCast = if (needCastCheck) castProfile.match(prefixText) else null

                val suffixOwnScore = suffixCast?.ownScore ?: 0.0
                val prefixOwnScore = prefixCast?.ownScore ?: 0.0
                val foreignLeadScore = suffixCast?.foreignLeadScore ?: 0.0
                val foreignLeadName = suffixCast?.foreignLeadName
                val suffixZeroWithPrefixCast = castProfile.reliable &&
                    suffixCast != null &&
                    suffixCast.ownScore == 0.0 &&
                    prefixCast != null &&
                    (prefixCast.protagonistHits + prefixCast.supportingHits) >= 1

                val spatialCastTakeover = isLastOwn &&
                    suffixLen >= SPATIAL_MIN_SUFFIX_CHARS &&
                    suffixLen >= (text.length * SPATIAL_MIN_SUFFIX_RATIO).toInt() &&
                    suffixCast != null &&
                    suffixCast.ownScore == 0.0 &&
                    suffixCast.foreignLeadScore >= SPATIAL_MIN_FOREIGN_LEAD_SCORE &&
                    suffixCast.foreignLeadName != null &&
                    !prefixText.contains(suffixCast.foreignLeadName) &&
                    (selfCos <= SPATIAL_MAX_SELF_COSINE ||
                        suffixScore.ratio <= SPATIAL_MAX_SUFFIX_RATIO ||
                        suffixScore.rawCos <= SPATIAL_MAX_SUFFIX_RAW_COSINE)

                val embeddedHeading = isEmbedded &&
                    (selfCos <= EMBEDDED_MAX_SELF_COSINE ||
                        (castProfile.reliable && suffixCast != null && suffixCast.ownScore == 0.0) ||
                        suffixScore.ratio <= EMBEDDED_MAX_SUFFIX_RATIO)

                val salientGate = looseSalientGate && (
                    !castProfile.reliable ||
                        suffixOwnScore == 0.0 ||
                        (suffixCast?.protagonistHits == 0 && (drop >= 0.30 || foreignLeadScore >= 3.0))
                    )

                if (!spatialCastTakeover && !embeddedHeading && !salientGate) {
                    return@forEach
                }

                val suffixPersonFlip = V8NarrationStyle.isPersonFlip(
                    V8NarrationStyle.analyze(prefixText),
                    V8NarrationStyle.analyze(suffixText)
                )
                val zeroCastBonus = if (castProfile.reliable && suffixOwnScore == 0.0) 0.8 else 0.0
                val priority = drop +
                    zeroCastBonus +
                    (if (spatialCastTakeover) 1.0 else 0.0) +
                    (if (embeddedHeading) 1.2 else 0.0) +
                    (if (foreignLeadScore >= SPATIAL_MIN_FOREIGN_LEAD_SCORE) 0.4 else 0.0) +
                    (if (suffixPersonFlip) 0.25 else 0.0) +
                    (0.20 - selfCos).coerceAtLeast(0.0)

                if (priority > bestPriority) {
                    bestPriority = priority
                    best = V8SalientMidSpliceResult(
                        offset = offset,
                        prefixRatio = prefixScore.ratio,
                        suffixRatio = suffixScore.ratio,
                        prefixRawCos = prefixScore.rawCos,
                        suffixRawCos = suffixScore.rawCos,
                        selfCosine = selfCos,
                        drop = drop,
                        spatialCastTakeover = spatialCastTakeover,
                        embeddedHeading = embeddedHeading,
                        salientGate = salientGate,
                        foreignLeadScore = foreignLeadScore,
                        foreignLeadName = foreignLeadName,
                        prefixOwnScore = prefixOwnScore,
                        suffixOwnScore = suffixOwnScore,
                        suffixZeroWithPrefixCast = suffixZeroWithPrefixCast,
                        suffixPersonFlip = suffixPersonFlip
                    )
                }
            }
            return best
        }

        fun pairwiseCosine(textA: String, textB: String): Double {
            if (textA.isBlank() || textB.isBlank()) return 0.0
            val left = extractCounts(textA, 0, textA.length, MAX_CHARS)
            val right = extractCounts(textB, 0, textB.length, MAX_CHARS)
            return cosineMaps(left, normOf(left), right, normOf(right))
        }

        internal fun dfWeight(df: Int, refCount: Int): Double {
            if (df <= 1) return 1.0
            val effectiveDfMinus1 = if (refCount > 5 && refCount > 1) {
                ((df - 1) * 4.0 / (refCount - 1)).coerceAtMost(4.0)
            } else {
                (df - 1).coerceAtMost(4).toDouble()
            }
            return 1.0 + 0.5 * effectiveDfMinus1
        }

        private fun extractCounts(text: String, startOffset: Int, endOffset: Int, maxChars: Int): IntIntMap {
            val end = minOf(endOffset, startOffset + maxChars, text.length)
            val capacity = minOf((end - startOffset).coerceAtLeast(16), 2048)
            val counts = IntIntMap(capacity)
            if (end - startOffset < 2) return counts

            var prevCjk = 0
            var hasPrev = false
            for (i in startOffset until end) {
                val code = text[i].code
                if (code in 0x4e00..0x9fff) {
                    if (hasPrev) {
                        val packed = (prevCjk shl 16) or code
                        if (Arrays.binarySearch(FUNC_BIGRAMS_SORTED, packed) < 0) {
                            counts.add(packed, 1)
                        }
                    }
                    prevCjk = code
                    hasPrev = true
                }
            }
            return counts
        }

        private fun normOf(map: IntIntMap): Double {
            var sumSq = 0.0
            map.forEach { _, count ->
                val d = count.toDouble()
                sumSq += d * d
            }
            return sqrt(sumSq)
        }

        private fun cosineMaps(left: IntIntMap, leftNorm: Double, right: IntIntMap, rightNorm: Double): Double {
            if (leftNorm <= 0.0 || rightNorm <= 0.0 || left.size == 0 || right.size == 0) return 0.0
            val smaller = if (left.size <= right.size) left else right
            val larger = if (left.size <= right.size) right else left
            var dot = 0.0
            smaller.forEach { key, count ->
                val other = larger.getOrZero(key)
                if (other > 0) {
                    dot += count.toDouble() * other.toDouble()
                }
            }
            return (dot / (leftNorm * rightNorm)).coerceIn(0.0, 1.0)
        }

        private const val MAX_CHARS = 4_000
        private const val MAX_DEDUP_CHARS = 2_500
        private const val NEAR_DUPLICATE_SIMILARITY_THRESHOLD = 0.90
        private const val MIN_CHAPTER_SALIENT_TYPES = 10
        private const val LOO_DENOM_FLOOR = 0.02
        private const val DEFAULT_MIN_PREFIX_CHARS = 160
        private const val DEFAULT_MIN_SUFFIX_CHARS = 350
        private const val EMBEDDED_MIN_PREFIX_CHARS = 200
        private const val EMBEDDED_MIN_SUFFIX_CHARS = 300
        private const val GRID_STRIDE_CHARS = 128
        private const val MAX_GRID_OFFSETS = 24

        private const val SALIENT_GATE_MIN_PREFIX_CHARS = 180
        private const val SALIENT_GATE_MIN_SUFFIX_PERCENT = 18
        private const val SALIENT_GATE_MIN_PREFIX_RATIO = 0.36
        private const val SALIENT_GATE_MAX_SUFFIX_RATIO = 0.36
        private const val SALIENT_GATE_MAX_SUFFIX_RAW_COSINE = 0.18
        private const val SALIENT_GATE_MIN_DROP = 0.22
        private const val SALIENT_GATE_MAX_SELF_COS = 0.135

        private const val SPATIAL_MIN_SUFFIX_CHARS = 360
        private const val SPATIAL_MIN_SUFFIX_RATIO = 0.22
        private const val SPATIAL_MIN_FOREIGN_LEAD_SCORE = 3.0
        private const val SPATIAL_MAX_SELF_COSINE = 0.16
        private const val SPATIAL_MAX_SUFFIX_RATIO = 0.40
        private const val SPATIAL_MAX_SUFFIX_RAW_COSINE = 0.19
        private const val EMBEDDED_MAX_SELF_COSINE = 0.17
        private const val EMBEDDED_MAX_SUFFIX_RATIO = 0.42

        // Exact 130 universal closed-class function bigrams from Exp 1 (packed sorted IntArray for zero-alloc lookup).
        private val FUNC_BIGRAMS_SORTED: IntArray = listOf(
            "的是", "了一", "自己", "说道", "一个", "没有", "不是", "这个", "那个", "他们", "她们", "我们", "你们",
            "它们", "什么", "怎么", "如何", "为何", "知道", "觉得", "感觉", "以为", "认为", "可以", "能够", "应该",
            "必须", "因为", "所以", "但是", "然而", "虽然", "如果", "要是", "还是", "只是", "已经", "曾经", "正在",
            "这样", "那样", "这里", "那里", "哪里", "此时", "此刻", "当时", "现在", "以后", "以前", "之后", "之前",
            "起来", "下去", "下来", "上去", "出来", "进来", "过来", "过去", "看着", "望着", "盯着", "听着", "笑着",
            "问道", "笑道", "答道", "开口", "摇头", "点头", "转身", "起身", "突然", "忽然", "立刻", "马上", "连忙",
            "急忙", "赶紧", "微微", "轻轻", "缓缓", "慢慢", "其实", "原来", "结果", "毕竟", "不过", "而且", "并且",
            "或者", "似乎", "仿佛", "好像", "大概", "或许", "也许", "肯定", "当然", "自然", "果然", "确实", "真的",
            "居然", "竟然", "简直", "几乎", "完全", "一直", "总是", "不由", "片刻", "瞬间", "同时", "一边", "继续",
            "开始", "众人", "对方", "两人", "二人", "心中", "心里", "眼神", "目光", "声音", "时候", "地方", "事情"
        ).map { bigram -> (bigram[0].code shl 16) or bigram[1].code }.sorted().toIntArray()
    }
}

internal class IntIntMap(initialCapacity: Int) {
    private var keys = IntArray(tableSize(initialCapacity))
    private var values = IntArray(keys.size)
    private var mask = keys.size - 1
    private var threshold = (keys.size * 2) / 3
    var size: Int = 0
        private set

    fun getOrZero(key: Int): Int {
        var slot = mix(key) and mask
        while (true) {
            val k = keys[slot]
            if (k == 0) return 0
            if (k == key) return values[slot]
            slot = (slot + 1) and mask
        }
    }

    fun add(key: Int, delta: Int) {
        if (size >= threshold) rehash()
        var slot = mix(key) and mask
        while (true) {
            val k = keys[slot]
            if (k == 0) {
                keys[slot] = key
                values[slot] = delta
                size += 1
                return
            }
            if (k == key) {
                values[slot] += delta
                return
            }
            slot = (slot + 1) and mask
        }
    }

    inline fun forEach(action: (key: Int, value: Int) -> Unit) {
        for (i in keys.indices) {
            val k = keys[i]
            if (k != 0) action(k, values[i])
        }
    }

    private fun rehash() {
        val oldKeys = keys
        val oldValues = values
        val newCap = oldKeys.size shl 1
        keys = IntArray(newCap)
        values = IntArray(newCap)
        mask = newCap - 1
        threshold = (newCap * 2) / 3
        for (i in oldKeys.indices) {
            val k = oldKeys[i]
            if (k != 0) {
                var slot = mix(k) and mask
                while (keys[slot] != 0) slot = (slot + 1) and mask
                keys[slot] = k
                values[slot] = oldValues[i]
            }
        }
    }

    private fun mix(x: Int): Int {
        var h = x * -0x61c88647
        h = h xor (h ushr 16)
        return h
    }

    private fun tableSize(cap: Int): Int {
        var n = 16
        val target = cap.coerceAtLeast(8) * 2
        while (n < target) n = n shl 1
        return n
    }
}

private class IntDoubleMap(initialCapacity: Int) {
    private var keys = IntArray(tableSize(initialCapacity))
    private var values = DoubleArray(keys.size)
    private var mask = keys.size - 1
    private var threshold = (keys.size * 2) / 3
    var size: Int = 0
        private set

    fun getOrZero(key: Int): Double {
        var slot = mix(key) and mask
        while (true) {
            val k = keys[slot]
            if (k == 0) return 0.0
            if (k == key) return values[slot]
            slot = (slot + 1) and mask
        }
    }

    fun put(key: Int, value: Double) {
        if (size >= threshold) rehash()
        var slot = mix(key) and mask
        while (true) {
            val k = keys[slot]
            if (k == 0) {
                keys[slot] = key
                values[slot] = value
                size += 1
                return
            }
            if (k == key) {
                values[slot] = value
                return
            }
            slot = (slot + 1) and mask
        }
    }

    private fun rehash() {
        val oldKeys = keys
        val oldValues = values
        val newCap = oldKeys.size shl 1
        keys = IntArray(newCap)
        values = DoubleArray(newCap)
        mask = newCap - 1
        threshold = (newCap * 2) / 3
        for (i in oldKeys.indices) {
            val k = oldKeys[i]
            if (k != 0) {
                var slot = mix(k) and mask
                while (keys[slot] != 0) slot = (slot + 1) and mask
                keys[slot] = k
                values[slot] = oldValues[i]
            }
        }
    }

    private fun mix(x: Int): Int {
        var h = x * -0x61c88647
        h = h xor (h ushr 16)
        return h
    }

    private fun tableSize(cap: Int): Int {
        var n = 16
        val target = cap.coerceAtLeast(8) * 2
        while (n < target) n = n shl 1
        return n
    }
}
