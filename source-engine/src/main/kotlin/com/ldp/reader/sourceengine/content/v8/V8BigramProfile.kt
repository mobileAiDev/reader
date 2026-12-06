package com.ldp.reader.sourceengine.content.v8

import kotlin.math.abs
import kotlin.math.sqrt

data class V8MidSpliceResult(
    val offset: Int,
    val prefixRatio: Double,
    val suffixRatio: Double,
    val suffixRawCosine: Double,
    val selfCosine: Double,
    val spatialCastTakeover: Boolean,
    val embeddedHeading: Boolean,
    val bigramTripleGate: Boolean,
    val foreignLeadScore: Double,
    val foreignLeadName: String?,
    val suffixOwnScore: Double,
    val suffixPersonFlip: Boolean
)

class V8BigramProfile(
    private val pooledCounts: Map<Int, Int>,
    private val pooledSumSq: Double,
    val looMedian: Double,
    val referenceCount: Int
) {
    private val pooledNorm: Double = sqrt(pooledSumSq)

    val reliable: Boolean
        get() = referenceCount >= 2 && pooledNorm > 0.0 && looMedian >= MIN_RELIABLE_LOO_MEDIAN

    fun cosine(text: String): Double {
        if (pooledNorm <= 0.0 || text.length < MIN_BIGRAM_TEXT_CHARS) return 0.0
        val counts = v8CjkBigramCounts(text.take(MAX_COMPARE_CHARS))
        if (counts.isEmpty()) return 0.0
        val norm = v8BigramNorm(counts)
        return v8BigramCosine(counts, norm, pooledCounts, pooledNorm)
    }

    fun relativeRatio(text: String): Double {
        if (looMedian <= 0.0) return 0.0
        return cosine(text) / looMedian
    }

    companion object {
        fun build(referenceTexts: List<String>): V8BigramProfile {
            val chapterMaps = referenceTexts
                .map { text -> v8CjkBigramCounts(text.take(MAX_REFERENCE_CHARS)) }
                .filter { counts -> counts.size >= MIN_CHAPTER_BIGRAM_TYPES }
            if (chapterMaps.size < 2) {
                return V8BigramProfile(emptyMap(), 0.0, 0.0, chapterMaps.size)
            }

            val pooled = HashMap<Int, Int>(4096)
            chapterMaps.forEach { counts ->
                counts.forEach { (key, count) ->
                    pooled[key] = (pooled[key] ?: 0) + count
                }
            }
            var pooledSumSq = 0.0
            pooled.values.forEach { count ->
                val d = count.toDouble()
                pooledSumSq += d * d
            }

            val looScores = chapterMaps.map { chCounts ->
                var cSumSq = 0.0
                var dotWithPooled = 0.0
                chCounts.forEach { (key, count) ->
                    val c = count.toDouble()
                    val p = (pooled[key] ?: 0).toDouble()
                    cSumSq += c * c
                    dotWithPooled += c * p
                }
                val dotWithRest = dotWithPooled - cSumSq
                val restSumSq = pooledSumSq - 2.0 * dotWithPooled + cSumSq
                if (cSumSq > 0.0 && restSumSq > 0.0 && dotWithRest > 0.0) {
                    (dotWithRest / sqrt(cSumSq * restSumSq)).coerceIn(0.0, 1.0)
                } else {
                    0.0
                }
            }.sorted()

            val middle = looScores.size / 2
            val looMedian = if (looScores.size % 2 == 1) {
                looScores[middle]
            } else {
                (looScores[middle - 1] + looScores[middle]) / 2.0
            }

            return V8BigramProfile(
                pooledCounts = pooled,
                pooledSumSq = pooledSumSq,
                looMedian = looMedian,
                referenceCount = chapterMaps.size
            )
        }

        fun scanMidChapterSplice(
            text: String,
            refProfile: V8BigramProfile,
            castProfile: V8BookCastProfile,
            embeddedHeadingOffsets: List<Int> = emptyList(),
            minPrefixChars: Int = DEFAULT_MIN_PREFIX_CHARS,
            minSuffixChars: Int = DEFAULT_MIN_SUFFIX_CHARS
        ): V8MidSpliceResult? {
            if (!refProfile.reliable || text.length < minPrefixChars + minSuffixChars) return null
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

            var best: V8MidSpliceResult? = null
            var bestPriority = Double.NEGATIVE_INFINITY

            candidates.forEach { offset ->
                val isEmbedded = offset in embeddedSet
                val isLastOwn = (offset == lastOwnOffset) && castProfile.reliable
                val prefix = text.substring(0, offset)
                val suffix = text.substring(offset)
                val prefixRawCos = refProfile.cosine(prefix)
                val suffixRawCos = refProfile.cosine(suffix)
                val prefixRatio = prefixRawCos / refProfile.looMedian
                val suffixRatio = suffixRawCos / refProfile.looMedian
                val selfCosine = v8BigramCosine(prefix, suffix)

                val needCastCheck = castProfile.reliable && (
                    isLastOwn ||
                        isEmbedded ||
                        (offset >= TRIPLE_GATE_MIN_PREFIX_CHARS &&
                            suffix.length >= DEFAULT_MIN_SUFFIX_CHARS &&
                            prefixRatio >= TRIPLE_GATE_MIN_PREFIX_RATIO &&
                            suffixRatio <= TRIPLE_GATE_MAX_SUFFIX_RATIO &&
                            suffixRawCos <= TRIPLE_GATE_MAX_SUFFIX_RAW_COSINE &&
                            (prefixRatio - suffixRatio) >= TRIPLE_GATE_MIN_DROP &&
                            selfCosine <= TRIPLE_GATE_MAX_SELF_COSINE)
                    )

                val suffixCast = if (needCastCheck) castProfile.match(suffix) else null
                val suffixOwnScore = suffixCast?.ownScore ?: 0.0
                val foreignLeadScore = suffixCast?.foreignLeadScore ?: 0.0
                val foreignLeadName = suffixCast?.foreignLeadName

                val spatialCastTakeover = isLastOwn &&
                    suffix.length >= SPATIAL_MIN_SUFFIX_CHARS &&
                    suffix.length >= (text.length * SPATIAL_MIN_SUFFIX_RATIO).toInt() &&
                    suffixCast != null &&
                    suffixCast.ownScore == 0.0 &&
                    suffixCast.foreignLeadScore >= SPATIAL_MIN_FOREIGN_LEAD_SCORE &&
                    suffixCast.foreignLeadName != null &&
                    !prefix.contains(suffixCast.foreignLeadName) &&
                    (selfCosine <= SPATIAL_MAX_SELF_COSINE ||
                        suffixRatio <= SPATIAL_MAX_SUFFIX_RATIO ||
                        suffixRawCos <= SPATIAL_MAX_SUFFIX_RAW_COSINE)

                val bigramTripleGate = offset >= TRIPLE_GATE_MIN_PREFIX_CHARS &&
                    suffix.length >= maxOf(DEFAULT_MIN_SUFFIX_CHARS, (text.length * TRIPLE_GATE_MIN_SUFFIX_PERCENT) / 100) &&
                    prefixRatio >= TRIPLE_GATE_MIN_PREFIX_RATIO &&
                    suffixRatio <= TRIPLE_GATE_MAX_SUFFIX_RATIO &&
                    suffixRawCos <= TRIPLE_GATE_MAX_SUFFIX_RAW_COSINE &&
                    (prefixRatio - suffixRatio) >= TRIPLE_GATE_MIN_DROP &&
                    selfCosine <= TRIPLE_GATE_MAX_SELF_COSINE &&
                    (!castProfile.reliable || (suffixCast != null && suffixCast.ownScore == 0.0))

                val embeddedHeading = isEmbedded &&
                    (selfCosine <= EMBEDDED_MAX_SELF_COSINE ||
                        (castProfile.reliable && suffixCast != null && suffixCast.ownScore == 0.0) ||
                        suffixRatio <= EMBEDDED_MAX_SUFFIX_RATIO)

                if (!spatialCastTakeover && !bigramTripleGate && !embeddedHeading) {
                    return@forEach
                }

                val suffixPersonFlip = V8NarrationStyle.isPersonFlip(
                    V8NarrationStyle.analyze(prefix),
                    V8NarrationStyle.analyze(suffix)
                )
                val priority = (prefixRatio - suffixRatio) +
                    (if (spatialCastTakeover) 1.0 else 0.0) +
                    (if (embeddedHeading) 1.2 else 0.0) +
                    (if (foreignLeadScore >= SPATIAL_MIN_FOREIGN_LEAD_SCORE) 0.4 else 0.0) +
                    (if (suffixPersonFlip) 0.25 else 0.0) +
                    (0.20 - selfCosine).coerceAtLeast(0.0)

                if (priority > bestPriority) {
                    bestPriority = priority
                    best = V8MidSpliceResult(
                        offset = offset,
                        prefixRatio = prefixRatio,
                        suffixRatio = suffixRatio,
                        suffixRawCosine = suffixRawCos,
                        selfCosine = selfCosine,
                        spatialCastTakeover = spatialCastTakeover,
                        embeddedHeading = embeddedHeading,
                        bigramTripleGate = bigramTripleGate,
                        foreignLeadScore = foreignLeadScore,
                        foreignLeadName = foreignLeadName,
                        suffixOwnScore = suffixOwnScore,
                        suffixPersonFlip = suffixPersonFlip
                    )
                }
            }
            return best
        }

        private const val MIN_RELIABLE_LOO_MEDIAN = 0.12
        private const val MIN_BIGRAM_TEXT_CHARS = 120
        private const val MIN_CHAPTER_BIGRAM_TYPES = 40
        private const val MAX_REFERENCE_CHARS = 4_000
        private const val MAX_COMPARE_CHARS = 4_000
        private const val DEFAULT_MIN_PREFIX_CHARS = 160
        private const val DEFAULT_MIN_SUFFIX_CHARS = 360
        private const val EMBEDDED_MIN_PREFIX_CHARS = 200
        private const val EMBEDDED_MIN_SUFFIX_CHARS = 300
        private const val GRID_STRIDE_CHARS = 128
        private const val MAX_GRID_OFFSETS = 24
        private const val SPATIAL_MIN_SUFFIX_CHARS = 380
        private const val SPATIAL_MIN_SUFFIX_RATIO = 0.22
        private const val SPATIAL_MIN_FOREIGN_LEAD_SCORE = 3.0
        private const val SPATIAL_MAX_SELF_COSINE = 0.16
        private const val SPATIAL_MAX_SUFFIX_RATIO = 0.45
        private const val SPATIAL_MAX_SUFFIX_RAW_COSINE = 0.20
        private const val TRIPLE_GATE_MIN_PREFIX_CHARS = 200
        private const val TRIPLE_GATE_MIN_SUFFIX_PERCENT = 20
        private const val TRIPLE_GATE_MIN_PREFIX_RATIO = 0.40
        private const val TRIPLE_GATE_MAX_SUFFIX_RATIO = 0.35
        private const val TRIPLE_GATE_MAX_SUFFIX_RAW_COSINE = 0.19
        private const val TRIPLE_GATE_MIN_DROP = 0.22
        private const val TRIPLE_GATE_MAX_SELF_COSINE = 0.135
        private const val EMBEDDED_MAX_SELF_COSINE = 0.17
        private const val EMBEDDED_MAX_SUFFIX_RATIO = 0.42
    }
}

internal fun v8CjkBigramCounts(text: String): Map<Int, Int> {
    if (text.length < 2) return emptyMap()
    val counts = HashMap<Int, Int>(minOf(text.length, 2048))
    var prevCjk = '\u0000'
    var hasPrev = false
    for (index in text.indices) {
        val ch = text[index]
        if (ch in '\u4e00'..'\u9fff') {
            if (hasPrev) {
                val packed = (prevCjk.code shl 16) or ch.code
                counts[packed] = (counts[packed] ?: 0) + 1
            }
            prevCjk = ch
            hasPrev = true
        }
    }
    return counts
}

internal fun v8BigramNorm(counts: Map<Int, Int>): Double {
    var sumSq = 0.0
    counts.values.forEach { count ->
        val d = count.toDouble()
        sumSq += d * d
    }
    return sqrt(sumSq)
}

internal fun v8BigramCosine(
    left: Map<Int, Int>,
    leftNorm: Double,
    right: Map<Int, Int>,
    rightNorm: Double
): Double {
    if (leftNorm <= 0.0 || rightNorm <= 0.0 || left.isEmpty() || right.isEmpty()) return 0.0
    val smaller = if (left.size <= right.size) left else right
    val larger = if (left.size <= right.size) right else left
    var dot = 0.0
    smaller.forEach { (key, count) ->
        val other = larger[key] ?: return@forEach
        dot += count.toDouble() * other.toDouble()
    }
    return (dot / (leftNorm * rightNorm)).coerceIn(0.0, 1.0)
}

internal fun v8BigramCosine(leftText: String, rightText: String): Double {
    val left = v8CjkBigramCounts(leftText)
    val right = v8CjkBigramCounts(rightText)
    return v8BigramCosine(left, v8BigramNorm(left), right, v8BigramNorm(right))
}
