package com.ldp.reader.sourceengine.content.v8

import java.net.URI
import java.util.Locale
import kotlin.math.abs

enum class V8CrossSourceVerdict {
    CONFIRMED_GENUINE,
    CONFIRMED_WRONG,
    UNDECIDED
}

data class V8CrossSourceCandidate(
    val sourceHost: String,
    val chapterTitle: String,
    val content: String,
    val sourceName: String = ""
)

data class V8CrossSourceClusterAnchor(
    val textSlice: String,
    val entities: Set<String>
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
        suspectSpliceOffset: Int? = null,
        peerMedianLength: Int? = null,
        primaryFragmentRisk: Boolean = false,
        primarySourceName: String = ""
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
        val primaryQuickSoup = V8FragmentCoherenceAnalyzer.quickSoupRisk(
            chapterTitle = primaryTitle,
            rawOrCleanedText = primaryContent,
            castProfile = bookCastProfile,
            peerMedianLength = peerMedianLength
        )
        val effectivePrimarySoupRisk = isCrossSourceSoupRisk(
            chapterTitle = primaryTitle,
            cleanedLen = primaryCleaned.length,
            quickSoup = primaryQuickSoup,
            peerMedianLength = peerMedianLength,
            explicitFragmentRisk = primaryFragmentRisk
        )
        val primaryIsPaginated = V8FragmentCoherenceAnalyzer.isPaginatedOrPartTitle(primaryTitle)
        val primaryCliffMaxAltLength: Int? = if (!primaryIsPaginated &&
            peerMedianLength != null &&
            peerMedianLength >= MIRROR_CLIFF_MIN_REF_LEN &&
            primaryCleaned.length in MIN_ALT_CLEANED_CHARS..(peerMedianLength * 55 / 100)
        ) {
            (peerMedianLength * 55) / 100
        } else {
            null
        }

        val seenHosts = HashSet<String>()
        val seenHostStems = HashSet<String>()
        val seenBrandStems = HashSet<String>()
        val evaluations = ArrayList<AltEvaluation>(alternateCandidates.size)
        for (candidate in alternateCandidates) {
            val altHost = normalizeHost(candidate.sourceHost)
            if (altHost.isBlank() ||
                areLikelyMirrorSources(primaryHost, candidate.sourceHost, primarySourceName, candidate.sourceName) ||
                !seenHosts.add(altHost)
            ) {
                continue
            }
            val altHostStem = hostCoreStem(candidate.sourceHost)
            if (altHostStem.length >= MIN_MIRROR_HOST_STEM_LEN && !seenHostStems.add(altHostStem)) {
                continue
            }
            val altBrandStem = sourceBrandStem(candidate.sourceName)
            if (altBrandStem.length >= MIN_MIRROR_BRAND_STEM_LEN && !seenBrandStems.add(altBrandStem)) {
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
            val altQuickSoup = V8FragmentCoherenceAnalyzer.quickSoupRisk(
                chapterTitle = candidate.chapterTitle,
                rawOrCleanedText = candidate.content,
                castProfile = bookCastProfile,
                peerMedianLength = peerMedianLength
            )
            val altIsSoup = isCrossSourceSoupRisk(
                chapterTitle = candidate.chapterTitle,
                cleanedLen = altCleaned.length,
                quickSoup = altQuickSoup,
                peerMedianLength = peerMedianLength
            )
            val altIsPaginated = V8FragmentCoherenceAnalyzer.isPaginatedOrPartTitle(candidate.chapterTitle)
            val isMirroredShortStub = primaryCliffMaxAltLength != null &&
                !altIsPaginated &&
                altCleaned.length <= primaryCliffMaxAltLength &&
                wholeCos >= MIRROR_VERBATIM_WHOLE_COS &&
                hasReliableProfile &&
                primaryTailOwnScore == 0.0 &&
                primaryTailSalCos < MIRROR_TAIL_SAL_MAX
            val isMirroredSoup = (effectivePrimarySoupRisk || altIsSoup) &&
                wholeCos >= MIRROR_SOUP_WHOLE_COS &&
                abs(primaryCleaned.length - altCleaned.length) <= maxOf(400, (primaryCleaned.length * 35) / 100)
            val mirroredAntiPiracy = (effectivePrimarySoupRisk && wholeCos >= MIRROR_SOUP_WHOLE_COS) ||
                altIsSoup ||
                isMirroredShortStub ||
                isMirroredSoup

            evaluations.add(
                AltEvaluation(
                    wholeCos = wholeCos,
                    prefixCos = prefixCos,
                    tailCos = tailCos,
                    castOverlap = castOverlap,
                    altBookCastScore = altBookCastScore,
                    altBookSalCos = altBookSalCos,
                    altCleanedLength = altCleaned.length,
                    mirroredAntiPiracy = mirroredAntiPiracy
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

        val nonMirroredEvals = evaluations.filter { !it.mirroredAntiPiracy }
        val (verdict, reason) = if (validSpliceOffset != null) {
            val spliceAgreedNonMirrored = nonMirroredEvals.any {
                it.tailCos >= AGREEMENT_STRONG_COS && it.wholeCos >= SPLICE_WHOLE_AGREE_MIN_COS
            }
            val spliceAgreedButMirrored = !spliceAgreedNonMirrored && evaluations.any {
                it.mirroredAntiPiracy && it.tailCos >= AGREEMENT_STRONG_COS && it.wholeCos >= SPLICE_WHOLE_AGREE_MIN_COS
            }
            when {
                spliceAgreedNonMirrored ->
                    V8CrossSourceVerdict.CONFIRMED_GENUINE to "splice_tail_agreed"
                evaluations.any { eval ->
                    eval.prefixCos >= AGREEMENT_STRONG_COS &&
                        eval.tailCos < DIVERGENCE_MAX_COS &&
                        (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= SPLICE_BOOK_ALT_SALIENT_MIN_COS)
                } ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "splice_tail_diverged_from_book_alt"
                evaluations.any { eval ->
                    !eval.mirroredAntiPiracy &&
                        (effectivePrimarySoupRisk || primaryCliffMaxAltLength != null) &&
                        eval.altCleanedLength >= maxOf((primaryCleaned.length * 145) / 100, ((peerMedianLength ?: 0) * 65) / 100) &&
                        (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= SPLICE_BOOK_ALT_SALIENT_MIN_COS) &&
                        eval.tailCos < DIVERGENCE_MAX_COS
                } ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "mirrored_stub_diverged_from_full_alt"
                evaluations.any { eval ->
                    (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= WHOLE_BOOK_ALT_SALIENT_MIN_COS) &&
                        eval.wholeCos < DIVERGENCE_MAX_COS &&
                        eval.castOverlap < DIVERGENCE_CAST_OVERLAP_MAX
                } ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "whole_diverged_from_book_alt"
                spliceAgreedButMirrored || (effectivePrimarySoupRisk && nonMirroredEvals.isEmpty()) ->
                    V8CrossSourceVerdict.UNDECIDED to "mirrored_anti_piracy_refused"
                else ->
                    V8CrossSourceVerdict.UNDECIDED to "splice_inconclusive"
            }
        } else {
            val singleStrongAgree = nonMirroredEvals.any { eval ->
                eval.wholeCos >= AGREEMENT_STRONG_COS &&
                    eval.tailCos >= WHOLE_AGREE_TAIL_MIN_COS &&
                    (eval.castOverlap >= WHOLE_AGREE_CAST_OVERLAP_MIN || eval.tailCos >= WHOLE_AGREE_TAIL_STRONG_COS)
            }
            val dualMediumAgree = nonMirroredEvals.count { eval ->
                eval.wholeCos >= DUAL_AGREE_MIN_COS && eval.tailCos >= WHOLE_AGREE_TAIL_MIN_COS
            } >= 2
            val mirroredAgreementRefused = !singleStrongAgree && !dualMediumAgree && evaluations.any { eval ->
                eval.mirroredAntiPiracy &&
                    eval.wholeCos >= DUAL_AGREE_MIN_COS &&
                    eval.tailCos >= WHOLE_AGREE_TAIL_MIN_COS
            }
            val wrongAgainstBookAlt = evaluations.any { eval ->
                (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= WHOLE_BOOK_ALT_SALIENT_MIN_COS) &&
                    ((eval.wholeCos < DIVERGENCE_MAX_COS && eval.castOverlap < DIVERGENCE_CAST_OVERLAP_MAX) ||
                        (eval.tailCos < DIVERGENCE_MAX_COS &&
                            eval.wholeCos < AGREEMENT_STRONG_COS &&
                            hasReliableProfile &&
                            primaryTailOwnScore == 0.0 &&
                            primaryTailSalCos < DIVERGENCE_MAX_COS))
            }
            val stubDivergedFromFullAlt = evaluations.any { eval ->
                !eval.mirroredAntiPiracy &&
                    (effectivePrimarySoupRisk || primaryCliffMaxAltLength != null) &&
                    eval.altCleanedLength >= maxOf((primaryCleaned.length * 145) / 100, ((peerMedianLength ?: 0) * 65) / 100) &&
                    (eval.altBookCastScore >= BOOK_ALT_CAST_MIN_SCORE || eval.altBookSalCos >= WHOLE_BOOK_ALT_SALIENT_MIN_COS) &&
                    eval.tailCos < DIVERGENCE_MAX_COS
            }
            when {
                singleStrongAgree || dualMediumAgree ->
                    V8CrossSourceVerdict.CONFIRMED_GENUINE to if (singleStrongAgree) {
                        "whole_strong_alt_agreed"
                    } else {
                        "whole_multi_alt_agreed"
                    }
                stubDivergedFromFullAlt ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "mirrored_stub_diverged_from_full_alt"
                wrongAgainstBookAlt ->
                    V8CrossSourceVerdict.CONFIRMED_WRONG to "whole_diverged_from_book_alt"
                mirroredAgreementRefused ->
                    V8CrossSourceVerdict.UNDECIDED to "mirrored_anti_piracy_refused"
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

    fun isCoherentFullStoryForCrossSource(
        chapterTitle: String,
        rawContent: String,
        reasons: List<String> = emptyList(),
        bookCastProfile: V8BookCastProfile? = null,
        peerMedianLength: Int? = null
    ): Boolean {
        if (reasons.any {
                it.contains("fragmentSoup") ||
                    it.contains("extrapolated") ||
                    it.contains("duplicateChapterOf=") ||
                    it.contains("duplicateSuffixOf=")
            }
        ) {
            return false
        }
        val cleaned = cleanerDetector.cleanBody(rawContent, chapterTitle)
        if (cleaned.length < MIN_COHERENT_STORY_CHARS) return false
        val isPaginated = V8FragmentCoherenceAnalyzer.isPaginatedOrPartTitle(chapterTitle)
        if (!isPaginated &&
            peerMedianLength != null &&
            peerMedianLength >= NON_SOUP_CLIFF_MIN_REF_LEN &&
            cleaned.length < (peerMedianLength * 65) / 100
        ) {
            return false
        }
        val quickSoup = V8FragmentCoherenceAnalyzer.quickSoupRisk(
            chapterTitle = chapterTitle,
            rawOrCleanedText = rawContent,
            castProfile = bookCastProfile,
            peerMedianLength = peerMedianLength
        )
        return !isCrossSourceSoupRisk(
            chapterTitle = chapterTitle,
            cleanedLen = cleaned.length,
            quickSoup = quickSoup,
            peerMedianLength = peerMedianLength
        )
    }

    fun cleanedLength(rawContent: String, chapterTitle: String = ""): Int {
        return cleanerDetector.cleanBody(rawContent, chapterTitle).length
    }

    fun extractSubtitleKey(rawTitle: String): String {
        val normalized = rawTitle
            .replace('\u3000', ' ')
            .replace('\u00a0', ' ')
            .trim()
        if (normalized.isEmpty()) return ""
        val afterVolume = LEADING_VOLUME_PREFIX.replace(normalized, "").trim()
        val afterOrdinal = LEADING_CHAPTER_ORDINAL_PREFIX.replace(afterVolume, "").trim()
        return buildString(afterOrdinal.length) {
            afterOrdinal.forEach { ch ->
                when {
                    ch in 'a'..'z' || ch in '0'..'9' || ch in '\u4e00'..'\u9fff' -> append(ch)
                    ch in 'A'..'Z' -> append(ch.lowercaseChar())
                }
            }
        }
    }

    private fun isCrossSourceSoupRisk(
        chapterTitle: String,
        cleanedLen: Int,
        quickSoup: V8FragmentSoupResult,
        peerMedianLength: Int?,
        explicitFragmentRisk: Boolean = false
    ): Boolean {
        if (explicitFragmentRisk) return true
        val isPaginated = V8FragmentCoherenceAnalyzer.isPaginatedOrPartTitle(chapterTitle)
        if (!isPaginated &&
            peerMedianLength != null &&
            peerMedianLength >= NON_SOUP_CLIFF_MIN_REF_LEN &&
            cleanedLen < (peerMedianLength * 45) / 100 &&
            quickSoup.hardBreak &&
            quickSoup.tailRepeatRatio <= 0.075
        ) {
            return true
        }
        if (!quickSoup.confirmed && !quickSoup.suspect) return false
        val isShortCliff = !isPaginated &&
            peerMedianLength != null &&
            peerMedianLength >= NON_SOUP_CLIFF_MIN_REF_LEN &&
            cleanedLen < (peerMedianLength * 65) / 100
        if (isShortCliff || quickSoup.hardBreak || quickSoup.abruptEnding) {
            return true
        }
        val isFullLength = peerMedianLength == null ||
            peerMedianLength < NON_SOUP_CLIFF_MIN_REF_LEN ||
            isPaginated ||
            cleanedLen >= (peerMedianLength * 75) / 100
        if (!quickSoup.confirmed) {
            return false
        }
        if (isFullLength && quickSoup.maxForeignNameParaCount >= COHERENT_FOREIGN_LEAD_MIN_PARAS) {
            return false
        }
        return true
    }

    fun buildClusterAnchor(chapterTitle: String, rawContent: String): V8CrossSourceClusterAnchor {
        val cleaned = cleanerDetector.cleanBody(rawContent, chapterTitle)
        return V8CrossSourceClusterAnchor(
            textSlice = cleaned.take(MAX_SALIENT_CHARS),
            entities = V8BookCastProfile.extractCandidateNamesForCrossSource(cleaned)
        )
    }

    fun matchesConfirmedCluster(
        chapterTitle: String,
        rawContent: String,
        anchors: List<V8CrossSourceClusterAnchor>,
        peerMedianLength: Int? = null
    ): Boolean {
        if (anchors.isEmpty()) return false
        val cleaned = cleanerDetector.cleanBody(rawContent, chapterTitle)
        if (cleaned.length < MIN_COHERENT_STORY_CHARS) return false
        if (!V8FragmentCoherenceAnalyzer.isPaginatedOrPartTitle(chapterTitle) &&
            peerMedianLength != null &&
            peerMedianLength >= NON_SOUP_CLIFF_MIN_REF_LEN &&
            cleaned.length < (peerMedianLength * 70) / 100
        ) {
            return false
        }
        val candidateSlice = cleaned.take(MAX_SALIENT_CHARS)
        val maxCos = anchors.maxOf { anchor ->
            V8SalientNgramProfile.pairwiseCosine(candidateSlice, anchor.textSlice)
        }
        if (maxCos >= CLUSTER_MIN_COHERENCE_COS) return true
        val candidateEntities = V8BookCastProfile.extractCandidateNamesForCrossSource(cleaned)
        if (candidateEntities.isEmpty()) return false
        val maxSharedEntities = anchors.maxOf { anchor ->
            candidateEntities.count { name -> name in anchor.entities }
        }
        return maxSharedEntities >= 2 || (maxSharedEntities >= 1 && maxCos >= CLUSTER_ENTITY_FALLBACK_COS)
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
                host.startsWith("wap.") -> host = host.removePrefix("wap.")
                else -> return host
            }
        }
    }

    fun hostCoreStem(rawHost: String): String {
        val host = normalizeHost(rawHost)
        if (host.isBlank()) return ""
        val withoutTwoPartTld = TWO_PART_TLD_SUFFIXES.firstOrNull { host.endsWith(it) }?.let { suffix ->
            host.removeSuffix(suffix)
        } ?: if ('.' in host) {
            host.substringBeforeLast('.')
        } else {
            host
        }
        val coreLabel = withoutTwoPartTld.substringAfterLast('.')
        return coreLabel.replace(TRAILING_DIGITS_REGEX, "")
    }

    fun sourceBrandStem(rawName: String): String {
        val beforeHash = rawName.substringBefore('#').trim()
        if (beforeHash.isEmpty()) return ""
        val filtered = buildString(beforeHash.length) {
            beforeHash.forEach { ch ->
                when {
                    ch in 'a'..'z' || ch in '0'..'9' || ch in '\u4e00'..'\u9fff' -> append(ch)
                    ch in 'A'..'Z' -> append(ch.lowercaseChar())
                }
            }
        }
        return filtered.replace(TRAILING_DIGITS_REGEX, "")
    }

    fun areLikelyMirrorSources(
        primaryHost: String,
        altHost: String,
        primarySourceName: String = "",
        altSourceName: String = ""
    ): Boolean {
        val normPrimary = normalizeHost(primaryHost)
        val normAlt = normalizeHost(altHost)
        if (normPrimary.isNotBlank() && normPrimary == normAlt) return true
        val stemPrimary = hostCoreStem(primaryHost)
        val stemAlt = hostCoreStem(altHost)
        if (stemPrimary.length >= MIN_MIRROR_HOST_STEM_LEN && stemPrimary == stemAlt) return true
        val brandPrimary = sourceBrandStem(primarySourceName)
        val brandAlt = sourceBrandStem(altSourceName)
        return brandPrimary.length >= MIN_MIRROR_BRAND_STEM_LEN && brandPrimary == brandAlt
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
        val altBookSalCos: Double,
        val altCleanedLength: Int,
        val mirroredAntiPiracy: Boolean
    )

    const val MIN_PRIMARY_CLEANED_CHARS = 200
    private const val MIN_ALT_CLEANED_CHARS = 300
    private const val MIN_COHERENT_STORY_CHARS = 400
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
    private const val MIRROR_CLIFF_MIN_REF_LEN = 2_400
    private const val NON_SOUP_CLIFF_MIN_REF_LEN = 1_600
    private const val MIRROR_VERBATIM_WHOLE_COS = 0.92
    private const val MIRROR_SOUP_WHOLE_COS = 0.72
    private const val MIRROR_TAIL_SAL_MAX = 0.20
    private const val MIN_MIRROR_HOST_STEM_LEN = 4
    private const val MIN_MIRROR_BRAND_STEM_LEN = 2
    private const val COHERENT_FOREIGN_LEAD_MIN_PARAS = 3
    private const val CLUSTER_MIN_COHERENCE_COS = 0.14
    private const val CLUSTER_ENTITY_FALLBACK_COS = 0.08

    private val LEADING_VOLUME_PREFIX = Regex(
        """^(?:第?\s*[零〇一二两三四五六七八九十百千万壹贰叁肆伍陆七捌玖拾佰仟0-9０-９]+\s*[卷部篇册]\s*)+"""
    )
    private val LEADING_CHAPTER_ORDINAL_PREFIX = Regex(
        """^(?:第\s*[零〇一二两三四五六七八九十百千万壹贰叁肆伍陆七捌玖拾佰仟0-9０-９]+\s*[章节回节篇话幕集](?:\s*[（(][^）)]*[）)])?|[0-9０-９]{1,5}[\s.、:：\-_]+)[\s:：、.\-_]*"""
    )

    private val TWO_PART_TLD_SUFFIXES = listOf(
        ".com.cn", ".net.cn", ".org.cn", ".gov.cn", ".edu.cn",
        ".co.uk", ".com.tw", ".com.hk", ".org.tw", ".net.tw"
    )
    private val TRAILING_DIGITS_REGEX = Regex("""[0-9]+$""")
    private val HOST_FALLBACK_REGEX = Regex("""^(?:[a-zA-Z][a-zA-Z0-9+.-]*://)?([^/:?#]+)""")
}
