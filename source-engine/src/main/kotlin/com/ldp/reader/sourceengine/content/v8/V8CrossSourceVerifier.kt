package com.ldp.reader.sourceengine.content.v8

import java.net.URI
import java.util.Locale

enum class V8CrossSourceVerdict {
    CONFIRMED_GENUINE,
    CONFIRMED_WRONG,
    UNDECIDED
}

data class V8CrossSourceCandidate(
    val sourceHost: String,
    val chapterTitle: String,
    val content: String
)

data class V8CrossSourceVerdictResult(
    val verdict: V8CrossSourceVerdict,
    val pairedDifferentHostCount: Int,
    val bestWholeSalientCos: Double,
    val bestTailSalientCos: Double,
    val bestCastOverlapRatio: Double,
    val altBookOwnMatchScore: Double,
    val reason: String
)

object V8CrossSourceVerifier {
    private val cleanerDetector = V8PsbmtDetector(
        maxResultCacheEntries = 0,
        maxCleanCacheEntries = 0
    )
    private val qualityGate = V8ChapterQualityGate()

    fun verify(
        primaryHost: String,
        primaryTitle: String,
        primaryContent: String,
        alternateCandidates: List<V8CrossSourceCandidate>,
        bookCastProfile: V8BookCastProfile? = null,
        bookSalientProfile: V8SalientNgramProfile? = null,
        suspectSpliceOffset: Int? = null
    ): V8CrossSourceVerdictResult {
        val normPrimaryHost = normalizeHost(primaryHost)
        val primaryCleaned = cleanerDetector.cleanBody(primaryContent, primaryTitle)
        if (primaryCleaned.length < MIN_PRIMARY_CLEANED_CHARS) {
            return V8CrossSourceVerdictResult(
                verdict = V8CrossSourceVerdict.UNDECIDED,
                pairedDifferentHostCount = 0,
                bestWholeSalientCos = 0.0,
                bestTailSalientCos = 0.0,
                bestCastOverlapRatio = 0.0,
                altBookOwnMatchScore = 0.0,
                reason = "primary_too_short"
            )
        }

        val validSpliceOffset = suspectSpliceOffset?.takeIf { offset ->
            offset in MIN_SPLICE_PREFIX_CHARS until primaryCleaned.length &&
                (primaryCleaned.length - offset) >= MIN_SPLICE_TAIL_CHARS
        }

        val primaryEntities = extractEntities(primaryCleaned, bookCastProfile)
        val primaryWholeSlice = primaryCleaned.take(MAX_SALIENT_CHARS)
        val primaryTailSlice = if (validSpliceOffset != null) {
            primaryCleaned.substring(validSpliceOffset)
        } else {
            tailSlice(primaryCleaned, TAIL_FRACTION_PERCENT, MIN_TAIL_SLICE_CHARS)
        }
        val primaryPrefixSlice = validSpliceOffset?.let { offset ->
            primaryCleaned.substring(0, offset)
        }
        val hasReliableProfile = (bookCastProfile?.reliable == true) || (bookSalientProfile?.reliable == true)
        val primaryTailOwnScore = bookCastProfile?.takeIf { it.reliable }?.match(primaryTailSlice)?.ownScore ?: 0.0
        val primaryTailSalCos = bookSalientProfile?.takeIf { it.reliable }?.score(primaryTailSlice)?.rawCos ?: 0.0

        val seenHosts = HashSet<String>()
        val evaluations = ArrayList<AltEvaluation>(alternateCandidates.size)
        for (candidate in alternateCandidates) {
            val altHost = normalizeHost(candidate.sourceHost)
            if (altHost.isBlank() || altHost == normPrimaryHost || !seenHosts.add(altHost)) {
                continue
            }
            val quality = qualityGate.inspect(
                V8ChapterInput(index = 0, title = candidate.chapterTitle, content = candidate.content)
            )
            if (!quality.usableForStory) {
                continue
            }
            val altCleaned = cleanerDetector.cleanBody(candidate.content, candidate.chapterTitle)
            if (altCleaned.length < MIN_ALT_CLEANED_CHARS) {
                continue
            }

            val wholeCos = V8SalientNgramProfile.pairwiseCosine(
                primaryWholeSlice,
                altCleaned.take(MAX_SALIENT_CHARS)
            )

            val prefixCos: Double
            val tailCos: Double
            if (validSpliceOffset != null && primaryPrefixSlice != null) {
                val frac = (validSpliceOffset.toDouble() / primaryCleaned.length).coerceIn(0.15, 0.85)
                val altPrefixEnd = (altCleaned.length * frac).toInt()
                    .coerceIn(minOf(altCleaned.length, MIN_SPLICE_PREFIX_CHARS), altCleaned.length)
                val altWindowPrefixEnd = maxOf(validSpliceOffset + 250, altPrefixEnd).coerceAtMost(altCleaned.length)
                prefixCos = maxOf(
                    V8SalientNgramProfile.pairwiseCosine(primaryPrefixSlice, altCleaned.substring(0, altPrefixEnd)),
                    V8SalientNgramProfile.pairwiseCosine(primaryPrefixSlice, altCleaned.substring(0, altWindowPrefixEnd))
                )
                val altLaterHalfStart = (altCleaned.length * 45 / 100)
                    .coerceIn(0, (altCleaned.length - MIN_SPLICE_TAIL_CHARS).coerceAtLeast(0))
                val altPropTailStart = (altCleaned.length * frac).toInt()
                    .coerceIn(0, (altCleaned.length - MIN_SPLICE_TAIL_CHARS).coerceAtLeast(0))
                tailCos = maxOf(
                    V8SalientNgramProfile.pairwiseCosine(primaryTailSlice, altCleaned.substring(altLaterHalfStart)),
                    V8SalientNgramProfile.pairwiseCosine(primaryTailSlice, altCleaned.substring(altPropTailStart))
                )
            } else {
                prefixCos = wholeCos
                tailCos = V8SalientNgramProfile.pairwiseCosine(
                    primaryTailSlice,
                    tailSlice(altCleaned, TAIL_FRACTION_PERCENT, MIN_TAIL_SLICE_CHARS)
                )
            }

            val altEntities = extractEntities(altCleaned, bookCastProfile)
            val castOverlap = jaccardOverlap(primaryEntities, altEntities)
            val altBookCastScore = bookCastProfile?.takeIf { it.reliable }?.match(altCleaned)?.ownScore ?: 0.0
            val altBookSalCos = bookSalientProfile?.takeIf { it.reliable }?.score(altCleaned)?.rawCos ?: 0.0

            evaluations.add(
                AltEvaluation(
                    wholeCos = wholeCos,
                    prefixCos = prefixCos,
                    tailCos = tailCos,
                    castOverlap = castOverlap,
                    altBookCastScore = altBookCastScore,
                    altBookSalCos = altBookSalCos
                )
            )
        }

        if (evaluations.isEmpty()) {
            return V8CrossSourceVerdictResult(
                verdict = V8CrossSourceVerdict.UNDECIDED,
                pairedDifferentHostCount = 0,
                bestWholeSalientCos = 0.0,
                bestTailSalientCos = 0.0,
                bestCastOverlapRatio = 0.0,
                altBookOwnMatchScore = 0.0,
                reason = "no_valid_different_host_alt"
            )
        }

        val bestWhole = evaluations.maxOf { it.wholeCos }
        val bestTail = evaluations.maxOf { it.tailCos }
        val bestCastOverlap = evaluations.maxOf { it.castOverlap }
        val bestBookOwn = evaluations.maxOf { it.altBookCastScore }

        val (verdict, reason) = if (validSpliceOffset != null) {
            when {
                evaluations.any { it.tailCos >= AGREEMENT_STRONG_COS && it.wholeCos >= SPLICE_WHOLE_AGREE_MIN_COS } ->
                    V8CrossSourceVerdict.CONFIRMED_GENUINE to "splice_tail_agreed"
                evaluations.any { eval ->
                    eval.prefixCos >= AGREEMENT_STRONG_COS &&
                        eval.tailCos < DIVERGENCE_MAX_COS &&
                        (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= SPLICE_BOOK_ALT_SALIENT_MIN_COS)
                } ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "splice_tail_diverged_from_book_alt"
                evaluations.any { eval ->
                    (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= WHOLE_BOOK_ALT_SALIENT_MIN_COS) &&
                        eval.wholeCos < DIVERGENCE_MAX_COS &&
                        eval.castOverlap < DIVERGENCE_CAST_OVERLAP_MAX
                } ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "whole_diverged_from_book_alt"
                else ->
                    V8CrossSourceVerdict.UNDECIDED to "splice_inconclusive"
            }
        } else {
            val singleStrongAgree = evaluations.any { eval ->
                eval.wholeCos >= AGREEMENT_STRONG_COS &&
                    eval.tailCos >= WHOLE_AGREE_TAIL_MIN_COS &&
                    (eval.castOverlap >= WHOLE_AGREE_CAST_OVERLAP_MIN || eval.tailCos >= WHOLE_AGREE_TAIL_STRONG_COS)
            }
            val dualMediumAgree = evaluations.count { eval ->
                eval.wholeCos >= DUAL_AGREE_MIN_COS && eval.tailCos >= WHOLE_AGREE_TAIL_MIN_COS
            } >= 2
            val wrongAgainstBookAlt = evaluations.any { eval ->
                (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= WHOLE_BOOK_ALT_SALIENT_MIN_COS) &&
                    ((eval.wholeCos < DIVERGENCE_MAX_COS && eval.castOverlap < DIVERGENCE_CAST_OVERLAP_MAX) ||
                        (eval.tailCos < DIVERGENCE_MAX_COS &&
                            eval.wholeCos < AGREEMENT_STRONG_COS &&
                            hasReliableProfile &&
                            primaryTailOwnScore == 0.0 &&
                            primaryTailSalCos < DIVERGENCE_MAX_COS))
            }
            when {
                singleStrongAgree || dualMediumAgree ->
                    V8CrossSourceVerdict.CONFIRMED_GENUINE to if (singleStrongAgree) {
                        "whole_strong_alt_agreed"
                    } else {
                        "whole_multi_alt_agreed"
                    }
                wrongAgainstBookAlt ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "whole_diverged_from_book_alt"
                else ->
                    V8CrossSourceVerdict.UNDECIDED to "whole_inconclusive"
            }
        }

        return V8CrossSourceVerdictResult(
            verdict = verdict,
            pairedDifferentHostCount = evaluations.size,
            bestWholeSalientCos = bestWhole,
            bestTailSalientCos = bestTail,
            bestCastOverlapRatio = bestCastOverlap,
            altBookOwnMatchScore = bestBookOwn,
            reason = reason
        )
    }

    fun normalizeHost(raw: String): String {
        val trimmed = raw.substringBefore('#').trim()
        if (trimmed.isEmpty()) return ""
        val parsedHost = runCatching {
            if (trimmed.contains("://")) URI.create(trimmed).host else URI.create("https://$trimmed").host
        }.getOrNull()
        val fallbackHost = HOST_FALLBACK_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
        var host = (parsedHost ?: fallbackHost ?: "").trim().lowercase(Locale.ROOT)
        while (true) {
            when {
                host.startsWith("www.") -> host = host.removePrefix("www.")
                host.startsWith("m.") -> host = host.removePrefix("m.")
                else -> return host
            }
        }
    }

    private fun tailSlice(text: String, fractionPercent: Int, minChars: Int): String {
        if (text.length <= minChars) return text
        val start = (text.length * (100 - fractionPercent) / 100)
            .coerceIn(0, text.length - minChars)
        return text.substring(start)
    }

    private fun extractEntities(text: String, castProfile: V8BookCastProfile?): Set<String> {
        val out = LinkedHashSet<String>()
        out.addAll(V8BookCastProfile.extractCandidateNamesForCrossSource(text))
        if (castProfile != null && castProfile.reliable) {
            out.addAll(castProfile.match(text).matchedNames)
        }
        return out
    }

    private fun jaccardOverlap(left: Set<String>, right: Set<String>): Double {
        if (left.isEmpty() || right.isEmpty()) return 0.0
        val intersection = left.count { it in right }
        if (intersection == 0) return 0.0
        val union = left.size + right.size - intersection
        return intersection.toDouble() / union.coerceAtLeast(1)
    }

    private data class AltEvaluation(
        val wholeCos: Double,
        val prefixCos: Double,
        val tailCos: Double,
        val castOverlap: Double,
        val altBookCastScore: Double,
        val altBookSalCos: Double
    )

    private const val MIN_PRIMARY_CLEANED_CHARS = 200
    private const val MIN_ALT_CLEANED_CHARS = 300
    private const val MIN_SPLICE_PREFIX_CHARS = 160
    private const val MIN_SPLICE_TAIL_CHARS = 250
    private const val MIN_TAIL_SLICE_CHARS = 250
    private const val TAIL_FRACTION_PERCENT = 45
    private const val MAX_SALIENT_CHARS = 4_000

    private const val AGREEMENT_STRONG_COS = 0.42
    private const val SPLICE_WHOLE_AGREE_MIN_COS = 0.38
    private const val DUAL_AGREE_MIN_COS = 0.36
    private const val WHOLE_AGREE_CAST_OVERLAP_MIN = 0.35
    private const val WHOLE_AGREE_TAIL_MIN_COS = 0.25
    private const val WHOLE_AGREE_TAIL_STRONG_COS = 0.35
    private const val DIVERGENCE_MAX_COS = 0.16
    private const val DIVERGENCE_CAST_OVERLAP_MAX = 0.15
    private const val BOOK_ALT_CAST_MIN_SCORE = 4.0
    private const val WHOLE_BOOK_ALT_SALIENT_MIN_COS = 0.24
    private const val SPLICE_BOOK_ALT_SALIENT_MIN_COS = 0.20

    private val HOST_FALLBACK_REGEX = Regex("""^(?:[a-zA-Z][a-zA-Z0-9+.-]*://)?([^/:?#]+)""")
}
