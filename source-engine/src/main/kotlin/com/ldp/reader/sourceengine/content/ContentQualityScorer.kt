package com.ldp.reader.sourceengine.content

import com.ldp.reader.sourceengine.model.ContentQualityReport

internal data class PuaInspectionResult(
    val puaCount: Int,
    val effectiveLength: Int,
    val puaRatio: Double
) {
    val isWarning: Boolean
        get() = isSevere || (puaCount >= 3 && puaRatio >= 0.004)

    val isSevere: Boolean
        get() = puaCount >= 12 || (puaCount >= 3 && puaRatio >= 0.015)
}

internal object ContentGarbleInspector {
    private val UNDECODED_HEX_PUA_REGEX = Regex(
        """&#x(?:[eEfF][0-9a-fA-F]{3}|(?:[fF]|10)[0-9a-fA-F]{4});"""
    )

    private val MOJIBAKE_CLUSTER_REGEX = Regex(
        """锟斤拷|烫烫烫|屯屯屯|锛Œ|锛š|锛Ÿ|锛¡|銆‚|銆€|銆Š|銆‹|鈥滄|鈥濈|鈥œ|鈥¦|鈥斺|銆[偣傗乣冭]|锛[勬涔娌熶紒]"""
    )

    fun inspectPua(text: String): PuaInspectionResult {
        if (text.isEmpty()) return PuaInspectionResult(0, 0, 0.0)
        var decodedPuaCount = 0
        var nonWhitespaceCodePoints = 0
        var index = 0
        while (index < text.length) {
            val cp = Character.codePointAt(text, index)
            if (!Character.isWhitespace(cp)) {
                nonWhitespaceCodePoints++
            }
            if (cp in 0xE000..0xF8FF || Character.getType(cp) == Character.PRIVATE_USE.toInt()) {
                decodedPuaCount++
            }
            index += Character.charCount(cp)
        }
        var entityPuaCount = 0
        var entitySyntaxOverhead = 0
        if (text.contains("&#x", ignoreCase = true)) {
            UNDECODED_HEX_PUA_REGEX.findAll(text).forEach { match ->
                entityPuaCount++
                entitySyntaxOverhead += (match.value.length - 1).coerceAtLeast(0)
            }
        }
        val totalPua = decodedPuaCount + entityPuaCount
        val effectiveLen = (nonWhitespaceCodePoints - entitySyntaxOverhead).coerceAtLeast(1)
        val ratio = if (totalPua == 0) 0.0 else totalPua.toDouble() / effectiveLen.toDouble()
        return PuaInspectionResult(
            puaCount = totalPua,
            effectiveLength = effectiveLen,
            puaRatio = ratio
        )
    }

    fun hasMojibakeOrReplacementGarble(text: String): Boolean {
        if (text.isEmpty()) return false
        var replacementCount = 0
        for (ch in text) {
            if (ch == '\uFFFD') {
                replacementCount++
                if (replacementCount >= 4) return true
            }
        }
        val mojibakeCount = MOJIBAKE_CLUSTER_REGEX.findAll(text).take(4).count()
        return mojibakeCount >= 4 ||
            (replacementCount > 0 && mojibakeCount > 0 && replacementCount + mojibakeCount >= 4)
    }
}

class ContentQualityScorer {
    fun score(
        rawLength: Int,
        cleanedLength: Int,
        paragraphCount: Int,
        removedLineCount: Int,
        duplicateLineCount: Int,
        pollutionMarkers: List<String>,
        belongingReport: ContentBelongingReport = ContentBelongingReport(true, 100, emptyList()),
        cleanupRatioLength: Int = rawLength,
        cleanedContent: String = ""
    ): ContentQualityReport {
        val warnings = ArrayList<String>()
        var score = 100
        if (cleanedLength < 80) {
            warnings.add("content-unusable")
            score -= 70
        } else if (cleanedLength < 200) {
            warnings.add("content-too-short")
            score -= 35
        }
        if (paragraphCount < 2) {
            warnings.add("few-paragraphs")
            score -= 15
        }
        if (pollutionMarkers.isNotEmpty()) {
            warnings.add("pollution-lines-removed")
            score -= (pollutionMarkers.distinct().size * 8).coerceAtMost(32)
        }
        if ("shuffled-dom-antitheft" in pollutionMarkers) {
            warnings.add("shuffled-dom-antitheft")
            score -= 80
        }
        if (duplicateLineCount > 0) {
            warnings.add("duplicate-lines-removed")
            score -= (duplicateLineCount * 4).coerceAtMost(20)
        }
        if (cleanupRatioLength > 0 && cleanedLength * 100 / cleanupRatioLength < 20) {
            warnings.add("cleanup-ratio-unusable")
            score -= 40
        } else if (cleanupRatioLength > 0 && cleanedLength * 100 / cleanupRatioLength < 55) {
            warnings.add("large-cleanup-ratio")
            score -= 10
        }
        if (cleanedContent.isNotEmpty()) {
            val pua = ContentGarbleInspector.inspectPua(cleanedContent)
            if (pua.isWarning) {
                warnings.add("custom-font-pua-garbled")
                score -= if (pua.isSevere) 85 else 45
            }
            if (ContentGarbleInspector.hasMojibakeOrReplacementGarble(cleanedContent)) {
                warnings.add("charset-mojibake-garbled")
                score -= 80
            }
            val effectiveTextLength = minOf(cleanedLength, cleanedContent.length)
            if (effectiveTextLength < 350 && ANTI_PIRACY_PLACEHOLDER_REGEX.containsMatchIn(cleanedContent)) {
                warnings.add("anti-piracy-placeholder")
                score -= 85
            }
        }
        if (!belongingReport.belongsToChapter) {
            warnings.add("content-may-belong-to-other-book")
            score -= 70
        } else if (belongingReport.score < 85) {
            warnings.add("content-coherence-warning")
            score -= 20
        }
        return ContentQualityReport(
            qualityScore = score.coerceIn(0, 100),
            rawLength = rawLength,
            cleanedLength = cleanedLength,
            paragraphCount = paragraphCount,
            removedLineCount = removedLineCount,
            duplicateLineCount = duplicateLineCount,
            pollutionMarkers = pollutionMarkers.distinct(),
            warnings = warnings,
            coherenceScore = belongingReport.score,
            coherenceMarkers = belongingReport.markers
        )
    }

    companion object {
        private val ANTI_PIRACY_PLACEHOLDER_REGEX = Regex(
            """(?s)正在手打中|请稍等片刻.{0,16}刷新|内容更新后[，,\s]*请?(?:重新)?刷新页面"""
        )
    }
}
