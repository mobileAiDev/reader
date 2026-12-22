package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.content.v8.V8ChapterInput
import com.ldp.reader.sourceengine.content.v8.V8ChapterQualityGate
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerdict
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerifier
import com.ldp.reader.sourceengine.content.v8.V8SalientNgramProfile
import kotlin.math.abs

/** Result produced by [V9CrossSourceVerifier.verify] with offset-tolerant alignment metadata. */
data class V9CrossSourceVerdictResult(
    val verdict: V8CrossSourceVerdict,
    val pairedDifferentHostCount: Int,
    val alignedHostCount: Int,
    val bestAnchorScore: Double,
    val bestWholeSalientCos: Double,
    val bestTailSalientCos: Double,
    val matchedCandidate: V9AlternateChapterCandidate?,
    val anchorMatch: V9AnchorMatch?,
    val reason: String
)

/**
 * Offset-tolerant V9 cross-source verifier (`±5` chapter index/ordinal window).
 *
 * Aligns non-mirror alternate candidates using [V9SurgicalChapterStitcher.alignAlternateChapter]
 * plus optional [V9ChapterAnalyzer] and [V8SalientNgramProfile] verification, eliminating the
 * 10-chapter offset mis-kill bug where unaligned index mismatches caused false `CONFIRMED_WRONG`.
 */
object V9CrossSourceVerifier {
    private const val MIN_PRIMARY_CLEANED_CHARS = 120
    private const val MIN_ALT_CLEANED_CHARS = 120
    private const val MAX_SALIENT_CHARS = 6_000
    private const val MIN_ANCHOR_SCORE = 0.40
    private const val STRONG_WHOLE_AGREE_COS = 0.36
    private const val STRONG_TAIL_AGREE_COS = 0.25
    private const val DUAL_WHOLE_AGREE_COS = 0.26
    private const val DUAL_TAIL_AGREE_COS = 0.22
    private const val DIVERGE_MAX_COS = 0.14
    private const val MIN_ALT_BOOK_SALIENT_COS = 0.10
    private const val MIN_WHOLE_WRONG_TITLE_SIM = 0.70

    private val chapterNormalizer = ChapterNormalizer()
    private val qualityGate = V8ChapterQualityGate()
    private val stitcher = V9SurgicalChapterStitcher()

    fun verify(
        primaryHost: String,
        primarySourceName: String = "",
        primaryChapterIndex: Int,
        primaryTitle: String,
        primaryOrdinal: Int?,
        primaryContent: String,
        alternateCandidates: List<V9AlternateChapterCandidate>,
        analyzer: V9ChapterAnalyzer? = null,
        primaryAnalysis: V9ChapterAnalysis? = null,
        bookSalientProfile: V8SalientNgramProfile? = null,
        primaryPrevTail: String? = null,
        primaryNextHead: String? = null,
        suspectCutParaIndex: Int? = null,
        memStyleIn: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_STYLE_SIZE),
        memPlotIn: FloatArray = FloatArray(V9BookMemorySnapshot.MEM_PLOT_SIZE)
    ): V9CrossSourceVerdictResult {
        val primaryQuality = qualityGate.inspect(
            V8ChapterInput(index = primaryChapterIndex, title = primaryTitle, content = primaryContent)
        )
        val primaryClean = primaryQuality.cleanText
        val primaryParagraphs = V9CognitiveChapterValidator.splitCleanParagraphs(primaryClean)
        if (primaryClean.length < MIN_PRIMARY_CLEANED_CHARS || primaryParagraphs.isEmpty()) {
            return V9CrossSourceVerdictResult(
                verdict = V8CrossSourceVerdict.UNDECIDED,
                pairedDifferentHostCount = 0,
                alignedHostCount = 0,
                bestAnchorScore = 0.0,
                bestWholeSalientCos = 0.0,
                bestTailSalientCos = 0.0,
                matchedCandidate = null,
                anchorMatch = null,
                reason = "primary_too_short"
            )
        }

        val effectivePrimaryAnalysis = primaryAnalysis ?: analyzer?.let { activeAnalyzer ->
            activeAnalyzer.analyzeChapter(
                prevTail = primaryPrevTail,
                paragraphs = primaryParagraphs,
                nextHead = primaryNextHead,
                memStyleIn = memStyleIn,
                memPlotIn = memPlotIn
            )
        }
        val effectiveThresholds = analyzer?.thresholds ?: V9ModelThresholds.V10_CALIBRATED
        val primaryNeuralHealth = if (effectivePrimaryAnalysis != null && analyzer != null) {
            assessNeuralLocalHealth(effectivePrimaryAnalysis, analyzer.thresholds)
        } else {
            null
        }
        val primaryLocalVeto = primaryNeuralHealth != null && !primaryNeuralHealth.healthy
        val primaryStructProb = effectivePrimaryAnalysis?.let {
            it.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
                it.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
        } ?: 0f
        val effectiveCutPara = suspectCutParaIndex ?: effectivePrimaryAnalysis?.let { analysis ->
            if (analysis.cutParaIndex != null && (
                    V9CognitiveChapterValidator.isCutTriggeringMidSplice(analysis, effectiveThresholds) ||
                        primaryStructProb >= V9CognitiveChapterValidator.CUT_TRIGGER_STRUCTURAL_MIN_PROB ||
                        primaryLocalVeto
                    )
            ) {
                analysis.cutParaIndex
            } else {
                null
            }
        }
        val effectivePrimaryOrdinal = primaryOrdinal ?: chapterNormalizer.normalize(primaryTitle).ordinal
        val primarySubtitle = V8CrossSourceVerifier.extractSubtitleKey(primaryTitle)

        // Group candidates by normalized non-mirror host, deduplicating mirror stems/brands across hosts.
        val hostGroups = LinkedHashMap<String, MutableList<V9AlternateChapterCandidate>>()
        val seenStems = HashSet<String>()
        val seenBrands = HashSet<String>()
        val stemByHost = HashMap<String, String>()
        val brandByHost = HashMap<String, String>()
        for (candidate in alternateCandidates) {
            val altHost = V8CrossSourceVerifier.normalizeHost(candidate.sourceHost)
            if (altHost.isBlank()) continue
            if (V8CrossSourceVerifier.areLikelyMirrorSources(
                    primaryHost = primaryHost,
                    altHost = candidate.sourceHost,
                    primarySourceName = primarySourceName,
                    altSourceName = candidate.sourceName
                )
            ) {
                continue
            }
            if (!hostGroups.containsKey(altHost)) {
                val stem = V8CrossSourceVerifier.hostCoreStem(candidate.sourceHost)
                val brand = V8CrossSourceVerifier.sourceBrandStem(candidate.sourceName)
                if ((stem.length >= 4 && !seenStems.add(stem)) ||
                    (brand.length >= 2 && !seenBrands.add(brand))
                ) {
                    continue
                }
                stemByHost[altHost] = stem
                brandByHost[altHost] = brand
                hostGroups[altHost] = ArrayList()
            }
            hostGroups.getValue(altHost).add(candidate)
        }

        if (hostGroups.isEmpty()) {
            return V9CrossSourceVerdictResult(
                verdict = V8CrossSourceVerdict.UNDECIDED,
                pairedDifferentHostCount = 0,
                alignedHostCount = 0,
                bestAnchorScore = 0.0,
                bestWholeSalientCos = 0.0,
                bestTailSalientCos = 0.0,
                matchedCandidate = null,
                anchorMatch = null,
                reason = "no_valid_different_host_alt"
            )
        }

        val hasPrefixCut = effectiveCutPara != null && effectiveCutPara in 3 until primaryParagraphs.size
        val prefixParagraphs = if (hasPrefixCut) {
            primaryParagraphs.subList(0, effectiveCutPara!!)
        } else {
            primaryParagraphs.take(minOf(4, primaryParagraphs.size))
        }
        val primaryPrefixText = if (hasPrefixCut) {
            prefixParagraphs.joinToString("\n")
        } else {
            primaryClean.take(MAX_SALIENT_CHARS)
        }
        val primaryTailText = if (hasPrefixCut) {
            primaryParagraphs.subList(effectiveCutPara!!, primaryParagraphs.size).joinToString("\n")
        } else {
            val tailStart = ((primaryClean.length * 65) / 100).coerceAtMost((primaryClean.length - 120).coerceAtLeast(0))
            primaryClean.substring(tailStart)
        }

        val primaryHasSoupRisk = effectivePrimaryAnalysis?.let { analysis ->
            val th = analyzer?.thresholds ?: V9ModelThresholds.V10_CALIBRATED
            analysis.soupProb >= th.soupProbThreshold ||
                analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP] >= th.soupProbThreshold
        } == true

        val evaluations = ArrayList<HostAlignmentEval>(hostGroups.size)
        for ((_, rawGroup) in hostGroups) {
            val cleanedGroup = rawGroup.mapNotNull { cand ->
                val rawJoined = cand.paragraphs.joinToString("\n")
                val q = qualityGate.inspect(
                    V8ChapterInput(index = cand.chapterIndex, title = cand.chapterTitle, content = rawJoined)
                )
                if (!q.usableForStory || q.cleanText.length < MIN_ALT_CLEANED_CHARS) {
                    return@mapNotNull null
                }
                val paras = V9CognitiveChapterValidator.splitCleanParagraphs(q.cleanText)
                if (paras.isEmpty()) return@mapNotNull null
                CleanedCandidate(
                    raw = cand,
                    cleanText = q.cleanText,
                    paragraphs = paras,
                    parsedOrdinal = cand.chapterOrdinal ?: chapterNormalizer.normalize(cand.chapterTitle).ordinal,
                    subtitleKey = V8CrossSourceVerifier.extractSubtitleKey(cand.chapterTitle)
                )
            }
            if (cleanedGroup.isEmpty()) continue

            // Accept candidates inside ±5 around primaryChapterIndex OR anchored by matching subtitle/ordinal.
            val indexWindowProxies = cleanedGroup.mapNotNull { c ->
                if (abs(c.raw.chapterIndex - primaryChapterIndex) <= DEFAULT_MAX_OFFSET) {
                    c.raw.copy(paragraphs = c.paragraphs) to c
                } else {
                    null
                }
            }
            val ordinalAnchorProxies = cleanedGroup.mapNotNull { c ->
                val titleSubMatch = primarySubtitle.length >= 2 && c.subtitleKey == primarySubtitle
                val ordMatch = effectivePrimaryOrdinal != null &&
                    c.parsedOrdinal != null &&
                    abs(c.parsedOrdinal - effectivePrimaryOrdinal) <= DEFAULT_MAX_OFFSET
                if (titleSubMatch || ordMatch) {
                    val proxyIdx = c.parsedOrdinal ?: effectivePrimaryOrdinal ?: primaryChapterIndex
                    c.raw.copy(chapterIndex = proxyIdx, paragraphs = c.paragraphs) to c
                } else {
                    null
                }
            }

            val bestAnchorMatch = findBestAnchorMatch(
                prefixParagraphs = prefixParagraphs,
                primaryTitle = primaryTitle,
                primaryOrdinal = effectivePrimaryOrdinal,
                primaryChapterIndex = primaryChapterIndex,
                primaryHost = primaryHost,
                primarySourceName = primarySourceName,
                indexWindowProxies = indexWindowProxies.map { it.first },
                ordinalAnchorProxies = ordinalAnchorProxies.map { it.first },
                allowTitleOnlyFallback = true
            ) ?: continue

            val matchedCleaned = cleanedGroup.firstOrNull {
                it.raw.sourceHost == bestAnchorMatch.candidateChapter.sourceHost &&
                    it.raw.chapterTitle == bestAnchorMatch.candidateChapter.chapterTitle &&
                    it.paragraphs === bestAnchorMatch.candidateChapter.paragraphs
            } ?: continue

            val altWholeSlice = matchedCleaned.cleanText.take(MAX_SALIENT_CHARS)
            val wholeCos = V8SalientNgramProfile.pairwiseCosine(primaryClean.take(MAX_SALIENT_CHARS), altWholeSlice)

            val j = bestAnchorMatch.anchorParaIndexInB
            val altPrefixSlice = if (j >= 0 && j < matchedCleaned.paragraphs.size) {
                matchedCleaned.paragraphs.subList(0, j + 1).joinToString("\n")
            } else {
                altWholeSlice
            }
            val altTailSlice = if (hasPrefixCut && j >= 0 && j + 1 < matchedCleaned.paragraphs.size) {
                matchedCleaned.paragraphs.subList(j + 1, matchedCleaned.paragraphs.size).joinToString("\n")
            } else {
                val tailStart = ((matchedCleaned.cleanText.length * 65) / 100)
                    .coerceAtMost((matchedCleaned.cleanText.length - 120).coerceAtLeast(0))
                matchedCleaned.cleanText.substring(tailStart)
            }
            val prefixCos = V8SalientNgramProfile.pairwiseCosine(primaryPrefixText, altPrefixSlice)
            val tailCos = V8SalientNgramProfile.pairwiseCosine(primaryTailText, altTailSlice)

            val altHealthyByV9 = analyzer?.let { activeAnalyzer ->
                val altAnalysis = activeAnalyzer.analyzeChapter(
                    prevTail = primaryPrevTail,
                    paragraphs = matchedCleaned.paragraphs,
                    nextHead = primaryNextHead,
                    memStyleIn = memStyleIn,
                    memPlotIn = memPlotIn
                )
                assessNeuralLocalHealth(altAnalysis, activeAnalyzer.thresholds).healthy
            } ?: true
            val primaryBadOrSoupRisk = primaryHasSoupRisk || primaryLocalVeto
            val altIsMirroredSoup = (!altHealthyByV9 && wholeCos >= DUAL_WHOLE_AGREE_COS) ||
                (primaryBadOrSoupRisk && wholeCos >= STRONG_WHOLE_AGREE_COS &&
                    abs(primaryClean.length - matchedCleaned.cleanText.length) <=
                    maxOf(400, (primaryClean.length * 35) / 100))

            val altBookSalCos = bookSalientProfile?.takeIf { it.reliable }?.score(matchedCleaned.cleanText)?.rawCos ?: 0.0
            val primaryBookSalCos = bookSalientProfile?.takeIf { it.reliable }?.score(primaryClean)?.rawCos ?: 0.0

            evaluations.add(
                HostAlignmentEval(
                    candidate = matchedCleaned.raw,
                    anchorMatch = bestAnchorMatch,
                    wholeCos = wholeCos,
                    prefixCos = prefixCos,
                    tailCos = tailCos,
                    altHealthyByV9 = altHealthyByV9,
                    altIsMirroredSoup = altIsMirroredSoup,
                    altBookSalCos = altBookSalCos,
                    primaryBookSalCos = primaryBookSalCos
                )
            )
        }

        if (evaluations.isEmpty()) {
            return V9CrossSourceVerdictResult(
                verdict = V8CrossSourceVerdict.UNDECIDED,
                pairedDifferentHostCount = hostGroups.size,
                alignedHostCount = 0,
                bestAnchorScore = 0.0,
                bestWholeSalientCos = 0.0,
                bestTailSalientCos = 0.0,
                matchedCandidate = null,
                anchorMatch = null,
                reason = "no_aligned_alternate_in_window"
            )
        }

        val bestEval = evaluations.maxWithOrNull(
            compareBy<HostAlignmentEval> { if (it.altIsMirroredSoup) 0 else 1 }
                .thenBy { if (it.altHealthyByV9) 1 else 0 }
                .thenBy { it.anchorMatch.anchorScore }
                .thenBy { it.wholeCos }
        )!!

        val cleanEvals = evaluations.filter { !it.altIsMirroredSoup && it.altHealthyByV9 }
        val singleCleanAgree = cleanEvals.any { eval ->
            if (hasPrefixCut) {
                eval.anchorMatch.anchorScore >= MIN_ANCHOR_SCORE &&
                    eval.tailCos >= STRONG_TAIL_AGREE_COS &&
                    eval.wholeCos >= DUAL_WHOLE_AGREE_COS
            } else {
                (eval.wholeCos >= STRONG_WHOLE_AGREE_COS && eval.tailCos >= STRONG_TAIL_AGREE_COS) ||
                    (eval.anchorMatch.anchorScore >= 0.60 && eval.tailCos >= STRONG_TAIL_AGREE_COS)
            }
        }
        val dualCleanAgree = cleanEvals.count { eval ->
            eval.wholeCos >= DUAL_WHOLE_AGREE_COS && eval.tailCos >= DUAL_TAIL_AGREE_COS
        } >= 2

        val spliceDiverged = hasPrefixCut && cleanEvals.any { eval ->
            (eval.anchorMatch.anchorScore >= MIN_ANCHOR_SCORE || eval.prefixCos >= STRONG_WHOLE_AGREE_COS) &&
                eval.tailCos < DIVERGE_MAX_COS &&
                (eval.altBookSalCos >= MIN_ALT_BOOK_SALIENT_COS ||
                    effectivePrimaryAnalysis != null ||
                    bookSalientProfile?.reliable != true)
        }
        val wholeDiverged = !hasPrefixCut && cleanEvals.any { eval ->
            val strongSameChapterTitle = eval.anchorMatch.titleSimilarity >= MIN_WHOLE_WRONG_TITLE_SIM
            val primaryBadByNeural = primaryLocalVeto
            val bookProfileConfirmsDivergence = bookSalientProfile?.reliable == true &&
                eval.altBookSalCos >= MIN_ALT_BOOK_SALIENT_COS &&
                eval.primaryBookSalCos < DIVERGE_MAX_COS
            strongSameChapterTitle &&
                eval.wholeCos < DIVERGE_MAX_COS &&
                (primaryBadByNeural || bookProfileConfirmsDivergence || bookSalientProfile?.reliable != true)
        }

        val (verdict, reason) = when {
            !primaryLocalVeto && (singleCleanAgree || dualCleanAgree) ->
                V8CrossSourceVerdict.CONFIRMED_GENUINE to if (hasPrefixCut) {
                    "aligned_splice_tail_agreed"
                } else {
                    "aligned_alt_agreed"
                }
            spliceDiverged ->
                V8CrossSourceVerdict.CONFIRMED_WRONG to "splice_tail_diverged_from_aligned_alt"
            wholeDiverged ->
                V8CrossSourceVerdict.CONFIRMED_WRONG to "whole_diverged_from_aligned_alt"
            primaryLocalVeto ->
                V8CrossSourceVerdict.CONFIRMED_WRONG to if (evaluations.any { it.altIsMirroredSoup || !it.altHealthyByV9 }) {
                    "mirrored_bad_vetoed_by_local_neural"
                } else {
                    "local_neural_hard_veto"
                }
            evaluations.all { it.altIsMirroredSoup } ->
                V8CrossSourceVerdict.UNDECIDED to "mirrored_anti_piracy_refused"
            else ->
                V8CrossSourceVerdict.UNDECIDED to "aligned_inconclusive"
        }

        return V9CrossSourceVerdictResult(
            verdict = verdict,
            pairedDifferentHostCount = hostGroups.size,
            alignedHostCount = evaluations.size,
            bestAnchorScore = bestEval.anchorMatch.anchorScore,
            bestWholeSalientCos = bestEval.wholeCos,
            bestTailSalientCos = bestEval.tailCos,
            matchedCandidate = bestEval.candidate,
            anchorMatch = bestEval.anchorMatch,
            reason = reason
        )
    }

    private fun findBestAnchorMatch(
        prefixParagraphs: List<String>,
        primaryTitle: String,
        primaryOrdinal: Int?,
        primaryChapterIndex: Int,
        primaryHost: String,
        primarySourceName: String,
        indexWindowProxies: List<V9AlternateChapterCandidate>,
        ordinalAnchorProxies: List<V9AlternateChapterCandidate>,
        allowTitleOnlyFallback: Boolean
    ): V9AnchorMatch? {
        val m1 = if (indexWindowProxies.isNotEmpty()) {
            stitcher.alignAlternateChapter(
                healthyPrefixParagraphs = prefixParagraphs,
                primaryTitle = primaryTitle,
                primaryOrdinal = primaryChapterIndex,
                candidateChapters = indexWindowProxies,
                primaryHost = primaryHost,
                primarySourceName = primarySourceName
            )
        } else {
            null
        }
        val m2 = if (ordinalAnchorProxies.isNotEmpty()) {
            stitcher.alignAlternateChapter(
                healthyPrefixParagraphs = prefixParagraphs,
                primaryTitle = primaryTitle,
                primaryOrdinal = primaryOrdinal ?: primaryChapterIndex,
                candidateChapters = ordinalAnchorProxies,
                primaryHost = primaryHost,
                primarySourceName = primarySourceName
            )
        } else {
            null
        }
        val bestParaMatch = listOfNotNull(m1, m2).maxByOrNull { it.anchorScore }
        if (bestParaMatch != null) return bestParaMatch

        if (!allowTitleOnlyFallback) return null
        val t1 = if (indexWindowProxies.isNotEmpty()) {
            stitcher.alignAlternateChapter(
                healthyPrefixParagraphs = emptyList(),
                primaryTitle = primaryTitle,
                primaryOrdinal = primaryChapterIndex,
                candidateChapters = indexWindowProxies,
                primaryHost = primaryHost,
                primarySourceName = primarySourceName
            )
        } else {
            null
        }
        val t2 = if (ordinalAnchorProxies.isNotEmpty()) {
            stitcher.alignAlternateChapter(
                healthyPrefixParagraphs = emptyList(),
                primaryTitle = primaryTitle,
                primaryOrdinal = primaryOrdinal ?: primaryChapterIndex,
                candidateChapters = ordinalAnchorProxies,
                primaryHost = primaryHost,
                primarySourceName = primarySourceName
            )
        } else {
            null
        }
        return listOfNotNull(t1, t2).maxByOrNull { it.titleSimilarity }
    }

    private fun assessNeuralLocalHealth(
        analysis: V9ChapterAnalysis,
        th: V9ModelThresholds
    ): NeuralLocalHealth {
        val meanLocalProbe = if (analysis.paraProbeSummary.isEmpty()) {
            0f
        } else {
            analysis.paraProbeSummary.sumOf { it[1].toDouble() }.toFloat() / analysis.paraProbeSummary.size
        }
        val localCoherenceHealthy = analysis.paraProbeSummary.isNotEmpty() &&
            meanLocalProbe >= th.localCoherenceProbeMin &&
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_NON_STORY_OR_STUB] <
            th.nonStoryProbThreshold
        val soupLow = analysis.soupProb < th.soupProbThreshold &&
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP] < th.soupProbThreshold
        val contamCount = V9CognitiveChapterValidator.maxContiguousContamRun(
            analysis.paraContamProbs,
            th.paraContamThreshold
        )
        val structProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] +
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_VIP_SOUP]
        val storyAnomProb = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] + structProb
        val hasMidSplice = V9CognitiveChapterValidator.isCutTriggeringMidSplice(analysis, th) ||
            analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_MID_SPLICE] >= th.midSpliceProbThreshold ||
            (analysis.paraContamProbs.isNotEmpty() &&
                contamCount >= maxOf(2, analysis.paraContamProbs.size / 4))
        val wholeForeign = analysis.chapterProbs[V9ChapterAnalysis.CHAPTER_CLASS_WHOLE_FOREIGN] >=
            th.foreignChapterProbThreshold ||
            storyAnomProb >= th.storyAnomalyProbThreshold
        return NeuralLocalHealth(
            localCoherenceHealthy = localCoherenceHealthy,
            soupLow = soupLow,
            hasMidSplice = hasMidSplice,
            wholeForeign = wholeForeign
        )
    }

    private data class NeuralLocalHealth(
        val localCoherenceHealthy: Boolean,
        val soupLow: Boolean,
        val hasMidSplice: Boolean,
        val wholeForeign: Boolean
    ) {
        val healthy: Boolean
            get() = localCoherenceHealthy && soupLow && !hasMidSplice && !wholeForeign
    }

    private data class CleanedCandidate(
        val raw: V9AlternateChapterCandidate,
        val cleanText: String,
        val paragraphs: List<String>,
        val parsedOrdinal: Int?,
        val subtitleKey: String
    )

    private data class HostAlignmentEval(
        val candidate: V9AlternateChapterCandidate,
        val anchorMatch: V9AnchorMatch,
        val wholeCos: Double,
        val prefixCos: Double,
        val tailCos: Double,
        val altHealthyByV9: Boolean,
        val altIsMirroredSoup: Boolean,
        val altBookSalCos: Double,
        val primaryBookSalCos: Double
    )

    private const val DEFAULT_MAX_OFFSET = 5
}
