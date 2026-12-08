package com.ldp.reader.sourceengine.catalog

import com.ldp.reader.sourceengine.model.CanonicalChapter
import com.ldp.reader.sourceengine.model.CanonicalChapterList

class CatalogTitleEnricher(
    private val normalizer: ChapterNormalizer = ChapterNormalizer()
) {
    fun isSafeTitleUpgrade(currentTitle: String, candidateTitle: String): Boolean {
        val current = normalizer.normalize(currentTitle)
        if (current.ordinal == null) return false
        val canonicalCurrentTitle = ChapterTitleCanonicalizer.canonicalizeKnownUpdateDecoration(
            current.displayTitle
        )
        val hasDecorationUpgrade = canonicalCurrentTitle != current.displayTitle
        val hasEllipsis = mayContainEllipsis(current.displayTitle)
        if (!hasDecorationUpgrade && !hasEllipsis) return false
        val ellipsis = if (hasEllipsis) TRAILING_ELLIPSIS.find(current.displayTitle) else null
        if (!hasDecorationUpgrade && ellipsis == null) return false

        val candidate = normalizer.normalize(candidateTitle)
        if (current.ordinal != candidate.ordinal) return false
        if (hasDecorationUpgrade && candidate.displayTitle == canonicalCurrentTitle) {
            return true
        }
        if (ellipsis == null) return false
        if (mayContainEllipsis(candidate.displayTitle) && TRAILING_ELLIPSIS.containsMatchIn(candidate.displayTitle)) {
            return false
        }
        val titlePrefix = current.displayTitle.substring(0, ellipsis.range.first).trimEnd()
        return titlePrefix.isNotBlank() &&
            candidate.displayTitle.length > titlePrefix.length &&
            candidate.displayTitle.startsWith(titlePrefix)
    }

    fun hasSafeTitleUpgradeForSameKey(
        currentTitlesByKey: Map<String, String>,
        candidateTitlesByKey: Map<String, String>
    ): Boolean {
        return candidateTitlesByKey.any { (key, candidateTitle) ->
            currentTitlesByKey[key]?.let { currentTitle ->
                isSafeTitleUpgrade(currentTitle, candidateTitle)
            } == true
        }
    }

    fun enrich(
        primaryCatalog: CanonicalChapterList,
        candidateCatalogs: List<CanonicalChapterList>
    ): Result {
        val canonicalTitles = ArrayList<String>(primaryCatalog.chapters.size)
        var anyEllipsisCandidate = false
        for (primaryChapter in primaryCatalog.chapters) {
            val canonicalTitle = ChapterTitleCanonicalizer.canonicalizeKnownUpdateDecoration(
                primaryChapter.displayTitle
            )
            canonicalTitles.add(canonicalTitle)
            if (!anyEllipsisCandidate &&
                candidateCatalogs.isNotEmpty() &&
                primaryChapter.ordinal != null &&
                mayContainEllipsis(canonicalTitle)
            ) {
                anyEllipsisCandidate = true
            }
        }
        val candidatesByOrdinal = if (anyEllipsisCandidate) {
            candidateCatalogs
                .asSequence()
                .flatMap { catalog -> catalog.chapters.asSequence() }
                .mapNotNull { chapter -> chapter.ordinal?.let { ordinal -> ordinal to chapter } }
                .groupBy({ it.first }, { it.second })
        } else {
            emptyMap()
        }
        var upgradedCount = 0
        val chapters = primaryCatalog.chapters.mapIndexed { index, primaryChapter ->
            val canonicalPrimaryTitle = canonicalTitles[index]
            val canonicalPrimaryChapter = if (canonicalPrimaryTitle == primaryChapter.displayTitle) {
                primaryChapter
            } else {
                primaryChapter.copy(displayTitle = canonicalPrimaryTitle)
            }
            val upgradedTitle = if (
                anyEllipsisCandidate &&
                canonicalPrimaryChapter.ordinal != null &&
                mayContainEllipsis(canonicalPrimaryTitle)
            ) {
                upgradedTitle(
                    canonicalPrimaryChapter,
                    candidatesByOrdinal[canonicalPrimaryChapter.ordinal].orEmpty()
                )
            } else {
                null
            }
            val displayTitle = upgradedTitle ?: canonicalPrimaryTitle
            if (displayTitle == primaryChapter.displayTitle) {
                primaryChapter
            } else {
                upgradedCount += 1
                primaryChapter.copy(displayTitle = displayTitle)
            }
        }
        return Result(
            catalog = primaryCatalog.copy(chapters = chapters),
            upgradedCount = upgradedCount
        )
    }

    private fun upgradedTitle(
        primaryChapter: CanonicalChapter,
        candidates: List<CanonicalChapter>
    ): String? {
        if (primaryChapter.ordinal == null || candidates.isEmpty()) return null
        val current = normalizer.normalize(primaryChapter.displayTitle)
        val ordinal = current.ordinal ?: return null
        val canonicalCurrentTitle = ChapterTitleCanonicalizer.canonicalizeKnownUpdateDecoration(
            current.displayTitle
        )
        val hasDecorationUpgrade = canonicalCurrentTitle != current.displayTitle
        val ellipsis = if (mayContainEllipsis(current.displayTitle)) {
            TRAILING_ELLIPSIS.find(current.displayTitle)
        } else {
            null
        }
        if (!hasDecorationUpgrade && ellipsis == null) return null
        val titlePrefix = ellipsis?.let { current.displayTitle.substring(0, it.range.first).trimEnd() }
            ?.takeIf { it.isNotBlank() }

        val eligibleTitles = candidates.mapNotNull { candidate ->
            if (candidate.ordinal != null && candidate.ordinal != ordinal) return@mapNotNull null
            val candidateTitle = canonicalCompletionTitle(candidate.displayTitle)
            val normalizedCandidate = normalizer.normalize(candidateTitle)
            if (normalizedCandidate.ordinal != ordinal) return@mapNotNull null
            val safe = when {
                hasDecorationUpgrade && normalizedCandidate.displayTitle == canonicalCurrentTitle -> true
                titlePrefix != null ->
                    (!mayContainEllipsis(normalizedCandidate.displayTitle) ||
                        !TRAILING_ELLIPSIS.containsMatchIn(normalizedCandidate.displayTitle)) &&
                        normalizedCandidate.displayTitle.length > titlePrefix.length &&
                        normalizedCandidate.displayTitle.startsWith(titlePrefix)
                else -> false
            }
            candidateTitle.takeIf { safe }
        }
        return eligibleTitles
            .distinct()
            .singleOrNull()
    }

    private fun mayContainEllipsis(title: String): Boolean {
        return title.indexOf('…') >= 0 || title.indexOf("...") >= 0 || title.indexOf("．．．") >= 0
    }

    private fun canonicalCompletionTitle(title: String): String {
        return ChapterTitleCanonicalizer.canonicalizeKnownUpdateDecoration(
            normalizer.normalize(title).displayTitle
        )
    }

    data class Result(
        val catalog: CanonicalChapterList,
        val upgradedCount: Int
    )

    private companion object {
        val TRAILING_ELLIPSIS = Regex("""(?:\.{3,}|…+|．{3,})\s*$""")
    }
}
