package com.ldp.reader.sourceengine.content.v9

import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.catalog.ChapterTitleCanonicalizer
import com.ldp.reader.sourceengine.content.v8.V8CrossSourceVerifier
import kotlin.math.abs

/** Planned surgical repair strategy for a chapter. */
enum class V9RepairAction {
    NONE,
    WHOLE_CHAPTER_REPLACE,
    SUFFIX_GRAFT
}

/** Explicit repair plan output by [V9SurgicalChapterStitcher.planRepair]. */
data class V9RepairPlan(
    val action: V9RepairAction,
    val healthyPrefixEndPara: Int?,
    val cutParaIndex: Int?,
    val reason: String
)

/** Candidate alternate chapter from a non-mirror source for cross-source alignment/stitching. */
data class V9AlternateChapterCandidate(
    val sourceHost: String,
    val chapterIndex: Int,
    val chapterTitle: String,
    val paragraphs: List<String>,
    val sourceName: String = "",
    val chapterOrdinal: Int? = null
)

/** Result of aligning a primary chapter prefix/title against an alternate candidate chapter. */
data class V9AnchorMatch(
    val candidateChapter: V9AlternateChapterCandidate,
    val anchorParaIndexInB: Int,
    val anchorScore: Double,
    val titleSimilarity: Double = 0.0
)

/** Verification verdict produced by the caller/neural verifier on the spliced seam window. */
data class V9SeamVerification(
    val seamContamProb: Float,
    val soupIndex: Float,
    val cutTriggered: Boolean,
    val seamScore: Float = 1f - maxOf(seamContamProb, soupIndex),
    val reason: String = "ok"
)

/** Terminal outcome of [V9SurgicalChapterStitcher.stitchAndVerify]. */
enum class V9StitchStatus {
    NOT_NEEDED,
    SUFFIX_GRAFTED,
    REPLACED_WHOLE_CHAPTER,
    REJECTED
}

/** Explicit stitch outcome with zero silent fallback. */
data class V9StitchResult(
    val status: V9StitchStatus,
    val stitchedText: String?,
    val healthyPrefixText: String?,
    val cutParaIndex: Int?,
    val sourceHost: String?,
    val seamScore: Float?,
    val reason: String
)

/** Thresholds governing surgical plan generation, candidate alignment, and seam verification. */
data class V9StitcherConfig(
    val minHealthyPrefixParas: Int = 3,
    val maxChapterIndexOffset: Int = 5,
    val paraContamThreshold: Float = 0.55f,
    val cleanPrefixMaxContamProb: Float = 0.35f,
    val soupTriggerThreshold: Float = 0.45f,
    val minLastAnchorParaSimilarity: Double = 0.35,
    val minAnchorScore: Double = 0.40,
    val minWholeReplaceTitleSimilarity: Double = 0.40,
    val seamWindowRadiusParas: Int = 4,
    val maxSeamContamProb: Float = 0.35f,
    val maxSeamSoupIndex: Float = 0.35f
) {
    companion object {
        /** Builds stitcher thresholds derived from calibrated [V9ModelThresholds]. */
        fun fromThresholds(t: V9ModelThresholds): V9StitcherConfig {
            return V9StitcherConfig(
                paraContamThreshold = t.paraContamThreshold,
                cleanPrefixMaxContamProb = minOf(
                    0.50f,
                    (t.paraContamThreshold - 0.20f)
                        .coerceIn(minOf(0.35f, t.paraContamThreshold), t.paraContamThreshold)
                ),
                soupTriggerThreshold = maxOf(0.45f, t.soupProbThreshold),
                maxSeamContamProb = (t.midSpliceProbThreshold - 0.15f)
                    .coerceIn(minOf(0.35f, t.midSpliceProbThreshold), t.midSpliceProbThreshold),
                maxSeamSoupIndex = (t.soupProbThreshold - 0.15f)
                    .coerceIn(minOf(0.35f, t.soupProbThreshold), t.soupProbThreshold)
            )
        }
    }
}

/**
 * Cross-source paragraph-level surgical chapter stitcher.
 *
 * Plans repair (`NONE`, `SUFFIX_GRAFT`, `WHOLE_CHAPTER_REPLACE`), aligns alternate non-mirror sources
 * within `±5` chapter index offset via title similarity + 4-gram Jaccard/character-overlap anchor matching,
 * splices cleanly at paragraph boundaries, and accepts ONLY when [seamVerifier] passes on the seam window.
 */
class V9SurgicalChapterStitcher(
    private val config: V9StitcherConfig = V9StitcherConfig()
) {
    private val chapterNormalizer = ChapterNormalizer()

    /**
     * Determines whether a chapter needs no repair (`NONE`), prefix-preserving `SUFFIX_GRAFT(k*)`,
     * or `WHOLE_CHAPTER_REPLACE`. Requires at least 3 clean non-blank paragraphs before [cutParaIndex]
     * to plan a suffix graft.
     */
    fun planRepair(
        paragraphs: List<String>,
        paraContamProbs: FloatArray,
        cutParaIndex: Int?,
        soupIndex: Float,
        chapterState: V9BranchState
    ): V9RepairPlan {
        if (paragraphs.isNotEmpty()) {
            require(paraContamProbs.size == paragraphs.size) {
                "Expected paraContamProbs size ${paragraphs.size}, got ${paraContamProbs.size}"
            }
        }
        if (paragraphs.isEmpty()) {
            return V9RepairPlan(
                action = if (chapterState == V9BranchState.CIRCUIT_BROKEN) {
                    V9RepairAction.WHOLE_CHAPTER_REPLACE
                } else {
                    V9RepairAction.NONE
                },
                healthyPrefixEndPara = null,
                cutParaIndex = cutParaIndex,
                reason = if (chapterState == V9BranchState.CIRCUIT_BROKEN) "empty_primary_broken" else "empty_primary_healthy"
            )
        }

        val hasParaContam = paraContamProbs.any { it >= config.paraContamThreshold }
        val highSoup = soupIndex >= config.soupTriggerThreshold
        val hasCut = cutParaIndex != null && cutParaIndex in paragraphs.indices
        val broken = chapterState == V9BranchState.CIRCUIT_BROKEN

        if (!broken && !highSoup && !hasCut && !hasParaContam) {
            return V9RepairPlan(
                action = V9RepairAction.NONE,
                healthyPrefixEndPara = null,
                cutParaIndex = null,
                reason = "chapter_healthy"
            )
        }

        val effectiveCut = when {
            hasCut -> cutParaIndex!!
            hasParaContam -> paraContamProbs.indexOfFirst { it >= config.paraContamThreshold }
            else -> null
        }

        if (effectiveCut != null) {
            var prefixEnd = effectiveCut
            while (prefixEnd > 0 && paraContamProbs[prefixEnd - 1] >= config.cleanPrefixMaxContamProb) {
                prefixEnd -= 1
            }
            val nonBlankPrefixCount = paragraphs.subList(0, prefixEnd).count { it.isNotBlank() }
            val hasContamSuffix = prefixEnd < paragraphs.size
            if (prefixEnd >= config.minHealthyPrefixParas &&
                nonBlankPrefixCount >= config.minHealthyPrefixParas &&
                hasContamSuffix
            ) {
                return V9RepairPlan(
                    action = V9RepairAction.SUFFIX_GRAFT,
                    healthyPrefixEndPara = prefixEnd,
                    cutParaIndex = effectiveCut,
                    reason = "clean_prefix_before_cut"
                )
            }
        }

        return V9RepairPlan(
            action = V9RepairAction.WHOLE_CHAPTER_REPLACE,
            healthyPrefixEndPara = null,
            cutParaIndex = effectiveCut,
            reason = if (effectiveCut != null) "insufficient_healthy_prefix" else "whole_chapter_compromised"
        )
    }

    /**
     * Searches non-mirror [candidateChapters] within `±5` chapter index/ordinal offset using
     * normalized title similarity and prefix paragraph anchor matching (`A_{k*-3..k*-1}` against `B`).
     */
    fun alignAlternateChapter(
        healthyPrefixParagraphs: List<String>,
        primaryTitle: String,
        primaryOrdinal: Int?,
        candidateChapters: List<V9AlternateChapterCandidate>,
        primaryHost: String = "",
        primarySourceName: String = ""
    ): V9AnchorMatch? {
        if (candidateChapters.isEmpty()) return null

        val nonBlankAnchors = healthyPrefixParagraphs.filter { it.isNotBlank() }.takeLast(3)
        val normalizedPrimarySubtitle = normalizeSubtitle(primaryTitle)
        val effectivePrimaryOrdinal = primaryOrdinal ?: chapterNormalizer.normalize(primaryTitle).ordinal

        var bestMatch: V9AnchorMatch? = null
        var bestSelectionScore = Double.NEGATIVE_INFINITY

        for (candidate in candidateChapters) {
            if (candidate.sourceHost.isBlank() || candidate.paragraphs.isEmpty()) continue
            if (primaryHost.isNotBlank() &&
                V8CrossSourceVerifier.areLikelyMirrorSources(
                    primaryHost = primaryHost,
                    altHost = candidate.sourceHost,
                    primarySourceName = primarySourceName,
                    altSourceName = candidate.sourceName
                )
            ) {
                continue
            }

            val candOrdinal = candidate.chapterOrdinal
                ?: chapterNormalizer.normalize(candidate.chapterTitle).ordinal
                ?: candidate.chapterIndex
            if (effectivePrimaryOrdinal != null) {
                if (abs(candidate.chapterIndex - effectivePrimaryOrdinal) > config.maxChapterIndexOffset) {
                    continue
                }
            }

            val titleSim = computeTitleSimilarity(
                primarySubtitle = normalizedPrimarySubtitle,
                candidateTitle = candidate.chapterTitle,
                primaryOrdinal = effectivePrimaryOrdinal,
                candidateOrdinal = candOrdinal
            )

            if (nonBlankAnchors.isEmpty()) {
                if (titleSim < config.minWholeReplaceTitleSimilarity) continue
                val ordinalBonus = if (effectivePrimaryOrdinal != null) {
                    val delta = abs(candOrdinal - effectivePrimaryOrdinal).coerceAtMost(config.maxChapterIndexOffset)
                    1.0 - 0.1 * delta
                } else {
                    0.5
                }
                val combined = 0.75 * titleSim + 0.25 * ordinalBonus
                if (combined > bestSelectionScore) {
                    bestSelectionScore = combined
                    bestMatch = V9AnchorMatch(
                        candidateChapter = candidate,
                        anchorParaIndexInB = -1,
                        anchorScore = titleSim,
                        titleSimilarity = titleSim
                    )
                }
                continue
            }

            // Suffix graft anchor search: B[j] aligns to A[k*-1] and must leave B[j+1..end] non-empty.
            val candParas = candidate.paragraphs
            for (j in 0 until candParas.lastIndex) {
                val anchorLastSim = paragraphSimilarity(nonBlankAnchors.last(), candParas[j])
                if (anchorLastSim < config.minLastAnchorParaSimilarity) continue

                var weightedSum = 0.60 * anchorLastSim
                var weightTotal = 0.60
                if (nonBlankAnchors.size >= 2 && j >= 1) {
                    val s1 = paragraphSimilarity(nonBlankAnchors[nonBlankAnchors.size - 2], candParas[j - 1])
                    weightedSum += 0.25 * s1
                    weightTotal += 0.25
                }
                if (nonBlankAnchors.size >= 3 && j >= 2) {
                    val s2 = paragraphSimilarity(nonBlankAnchors[nonBlankAnchors.size - 3], candParas[j - 2])
                    weightedSum += 0.15 * s2
                    weightTotal += 0.15
                }
                val anchorScore = weightedSum / weightTotal
                if (anchorScore < config.minAnchorScore) continue

                val selectionScore = 0.85 * anchorScore + 0.15 * titleSim
                if (selectionScore > bestSelectionScore) {
                    bestSelectionScore = selectionScore
                    bestMatch = V9AnchorMatch(
                        candidateChapter = candidate,
                        anchorParaIndexInB = j,
                        anchorScore = anchorScore,
                        titleSimilarity = titleSim
                    )
                }
            }
        }
        return bestMatch
    }

    /**
     * Performs paragraph-level splice (`primary[0..k*-1] + alternate[j+1..end]`) or whole-chapter replacement
     * and accepts ONLY if [seamVerifier] confirms a clean seam (low `seamContamProb`, low `soupIndex`, no `cutTriggered`).
     */
    fun stitchAndVerify(
        primaryParagraphs: List<String>,
        repairPlan: V9RepairPlan,
        alternateParagraphs: List<String>,
        anchorMatch: V9AnchorMatch?,
        seamVerifier: (List<String>) -> V9SeamVerification
    ): V9StitchResult {
        if (repairPlan.action == V9RepairAction.NONE) {
            return V9StitchResult(
                status = V9StitchStatus.NOT_NEEDED,
                stitchedText = primaryParagraphs.joinToString("\n"),
                healthyPrefixText = null,
                cutParaIndex = null,
                sourceHost = null,
                seamScore = null,
                reason = repairPlan.reason
            )
        }

        if (anchorMatch == null) {
            return V9StitchResult(
                status = V9StitchStatus.REJECTED,
                stitchedText = null,
                healthyPrefixText = extractPrefixTextOrNull(primaryParagraphs, repairPlan),
                cutParaIndex = repairPlan.cutParaIndex,
                sourceHost = null,
                seamScore = null,
                reason = "no_aligned_alternate_candidate"
            )
        }

        val sourceHost = anchorMatch.candidateChapter.sourceHost
        if (repairPlan.action == V9RepairAction.WHOLE_CHAPTER_REPLACE) {
            if (alternateParagraphs.isEmpty() || alternateParagraphs.all { it.isBlank() }) {
                return V9StitchResult(
                    status = V9StitchStatus.REJECTED,
                    stitchedText = null,
                    healthyPrefixText = null,
                    cutParaIndex = repairPlan.cutParaIndex,
                    sourceHost = sourceHost,
                    seamScore = null,
                    reason = "empty_alternate_chapter"
                )
            }
            val verification = seamVerifier(alternateParagraphs)
            return if (isVerificationClean(verification)) {
                V9StitchResult(
                    status = V9StitchStatus.REPLACED_WHOLE_CHAPTER,
                    stitchedText = alternateParagraphs.joinToString("\n"),
                    healthyPrefixText = null,
                    cutParaIndex = repairPlan.cutParaIndex,
                    sourceHost = sourceHost,
                    seamScore = verification.seamScore,
                    reason = "whole_chapter_verified"
                )
            } else {
                V9StitchResult(
                    status = V9StitchStatus.REJECTED,
                    stitchedText = null,
                    healthyPrefixText = null,
                    cutParaIndex = repairPlan.cutParaIndex,
                    sourceHost = sourceHost,
                    seamScore = verification.seamScore,
                    reason = "seam_verification_failed:${verification.reason}"
                )
            }
        }

        // SUFFIX_GRAFT
        val kStar = repairPlan.healthyPrefixEndPara
        if (kStar == null || kStar < config.minHealthyPrefixParas || kStar > primaryParagraphs.size) {
            return V9StitchResult(
                status = V9StitchStatus.REJECTED,
                stitchedText = null,
                healthyPrefixText = null,
                cutParaIndex = repairPlan.cutParaIndex,
                sourceHost = sourceHost,
                seamScore = null,
                reason = "invalid_healthy_prefix_boundary"
            )
        }

        val prefixParagraphs = primaryParagraphs.subList(0, kStar)
        val healthyPrefixText = prefixParagraphs.joinToString("\n")
        val j = anchorMatch.anchorParaIndexInB
        if (j < 0 || j >= alternateParagraphs.lastIndex) {
            return V9StitchResult(
                status = V9StitchStatus.REJECTED,
                stitchedText = null,
                healthyPrefixText = healthyPrefixText,
                cutParaIndex = repairPlan.cutParaIndex,
                sourceHost = sourceHost,
                seamScore = null,
                reason = "insufficient_alternate_suffix"
            )
        }

        val suffixParagraphs = alternateParagraphs.subList(j + 1, alternateParagraphs.size)
        if (suffixParagraphs.all { it.isBlank() }) {
            return V9StitchResult(
                status = V9StitchStatus.REJECTED,
                stitchedText = null,
                healthyPrefixText = healthyPrefixText,
                cutParaIndex = repairPlan.cutParaIndex,
                sourceHost = sourceHost,
                seamScore = null,
                reason = "blank_alternate_suffix"
            )
        }

        val stitchedParagraphs = ArrayList<String>(prefixParagraphs.size + suffixParagraphs.size)
        stitchedParagraphs.addAll(prefixParagraphs)
        stitchedParagraphs.addAll(suffixParagraphs)

        val windowStart = (kStar - config.seamWindowRadiusParas).coerceAtLeast(0)
        val windowEnd = (kStar + config.seamWindowRadiusParas).coerceAtMost(stitchedParagraphs.size)
        val seamWindow = stitchedParagraphs.subList(windowStart, windowEnd)
        val verification = seamVerifier(seamWindow)

        return if (isVerificationClean(verification)) {
            V9StitchResult(
                status = V9StitchStatus.SUFFIX_GRAFTED,
                stitchedText = stitchedParagraphs.joinToString("\n"),
                healthyPrefixText = healthyPrefixText,
                cutParaIndex = repairPlan.cutParaIndex,
                sourceHost = sourceHost,
                seamScore = verification.seamScore,
                reason = "suffix_graft_seam_verified"
            )
        } else {
            V9StitchResult(
                status = V9StitchStatus.REJECTED,
                stitchedText = null,
                healthyPrefixText = healthyPrefixText,
                cutParaIndex = repairPlan.cutParaIndex,
                sourceHost = sourceHost,
                seamScore = verification.seamScore,
                reason = "seam_verification_failed:${verification.reason}"
            )
        }
    }

    private fun isVerificationClean(verification: V9SeamVerification): Boolean {
        return !verification.cutTriggered &&
            verification.seamContamProb <= config.maxSeamContamProb &&
            verification.soupIndex <= config.maxSeamSoupIndex
    }

    private fun extractPrefixTextOrNull(paragraphs: List<String>, repairPlan: V9RepairPlan): String? {
        val kStar = repairPlan.healthyPrefixEndPara ?: return null
        if (kStar <= 0 || kStar > paragraphs.size) return null
        return paragraphs.subList(0, kStar).joinToString("\n")
    }

    private fun normalizeSubtitle(rawTitle: String): String {
        val stripped = ChapterTitleCanonicalizer.canonicalizeKnownUpdateDecoration(rawTitle)
        return V8CrossSourceVerifier.extractSubtitleKey(stripped)
    }

    private fun computeTitleSimilarity(
        primarySubtitle: String,
        candidateTitle: String,
        primaryOrdinal: Int?,
        candidateOrdinal: Int
    ): Double {
        val candSubtitle = normalizeSubtitle(candidateTitle)
        if (primarySubtitle.isNotEmpty() && candSubtitle.isNotEmpty()) {
            if (primarySubtitle == candSubtitle) return 1.0
            val gramSim = ngramJaccard(primarySubtitle, candSubtitle, n = 2)
            val charDice = multisetCharDice(primarySubtitle, candSubtitle)
            return 0.60 * gramSim + 0.40 * charDice
        }
        return when {
            primaryOrdinal != null && candidateOrdinal == primaryOrdinal -> 0.75
            primaryOrdinal != null && abs(candidateOrdinal - primaryOrdinal) <= config.maxChapterIndexOffset -> 0.35
            else -> 0.0
        }
    }

    /** Computes normalized 4-gram Jaccard + character multiset Dice similarity between two paragraphs. */
    fun paragraphSimilarity(left: String, right: String): Double {
        val normLeft = normalizeParagraph(left)
        val normRight = normalizeParagraph(right)
        if (normLeft.isEmpty() || normRight.isEmpty()) return 0.0
        if (normLeft == normRight) return 1.0

        val n = minOf(4, minOf(normLeft.length, normRight.length)).coerceAtLeast(1)
        val jaccard = ngramJaccard(normLeft, normRight, n)
        val charDice = multisetCharDice(normLeft, normRight)
        return 0.65 * jaccard + 0.35 * charDice
    }

    private fun normalizeParagraph(raw: String): String {
        return buildString(raw.length) {
            raw.forEach { ch ->
                when {
                    ch in '\u4e00'..'\u9fff' || ch in 'a'..'z' || ch in '0'..'9' -> append(ch)
                    ch in 'A'..'Z' -> append(ch.lowercaseChar())
                }
            }
        }
    }

    private fun ngramJaccard(a: String, b: String, n: Int): Double {
        if (a.length < n || b.length < n) {
            return if (a == b) 1.0 else 0.0
        }
        val gramsA = HashSet<String>(a.length)
        for (i in 0..a.length - n) {
            gramsA.add(a.substring(i, i + n))
        }
        val gramsB = HashSet<String>(b.length)
        for (i in 0..b.length - n) {
            gramsB.add(b.substring(i, i + n))
        }
        val inter = gramsA.count { it in gramsB }
        val union = gramsA.size + gramsB.size - inter
        return if (union <= 0) 0.0 else inter.toDouble() / union.toDouble()
    }

    private fun multisetCharDice(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val countsA = HashMap<Char, Int>()
        a.forEach { ch -> countsA[ch] = (countsA[ch] ?: 0) + 1 }
        var overlap = 0
        b.forEach { ch ->
            val rem = countsA[ch] ?: 0
            if (rem > 0) {
                overlap += 1
                countsA[ch] = rem - 1
            }
        }
        return (2.0 * overlap.toDouble()) / (a.length + b.length).toDouble()
    }
}
