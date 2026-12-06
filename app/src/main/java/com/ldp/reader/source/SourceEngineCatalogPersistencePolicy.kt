package com.ldp.reader.source

import com.ldp.reader.model.bean.BookChapterBean
import com.ldp.reader.sourceengine.catalog.CatalogTitleEnricher
import com.ldp.reader.sourceengine.catalog.ChapterNormalizer

/**
 * Protects a persisted source catalog from a same-size rewrite masquerading as a refresh.
 * Existing rows must keep their stable route identity (same source and same book page for
 * encoded source-engine routes; volatile book metadata such as lastChapter, intro, or cover
 * that is embedded in the encoded link is ignored). Titles may stay identical or receive a
 * narrowly verified display-title repair (truncated-title completion, known
 * update-decoration removal, or placeholder/bare-ordinal completion); new rows may be
 * appended at the tail or aligned structurally within bounded single-source edit thresholds.
 */
internal object SourceEngineCatalogPersistencePolicy {
    private const val MIN_STRUCTURAL_REALIGN_CHAPTERS = 4
    private val chapterNormalizer = ChapterNormalizer()
    private val titleEnricher = CatalogTitleEnricher(chapterNormalizer)
    private val PLACEHOLDER_TITLES = setOf("无标题", "未命名", "待更新", "章节名缺失")
    private val BARE_ORDINAL_TITLE = Regex(
        """^(?:第\s*[0-9０-９零〇○一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+\s*[章节回话卷]|[0-9０-９]+)\s*[:：.\-、]*$"""
    )

    data class Evaluation(
        val compatible: Boolean,
        val changed: Boolean,
        val safeTitleUpgrades: Int,
        val appendedChapters: Int,
        val refreshedRoutes: Int = 0,
        val structuralRealigned: Boolean = false
    )

    fun evaluate(
        persisted: List<BookChapterBean>,
        candidate: List<BookChapterBean>
    ): Evaluation {
        if (candidate.isEmpty()) return rejected()
        if (!hasStableUniqueRoutes(candidate)) return rejected()
        if (persisted.isEmpty()) {
            return Evaluation(
                compatible = true,
                changed = true,
                safeTitleUpgrades = 0,
                appendedChapters = candidate.size
            )
        }
        // A legacy catalog with blank or duplicate routes cannot be used as a safe comparison
        // baseline. A fully valid candidate is allowed to replace it as an explicit repair.
        if (!hasStableUniqueRoutes(persisted)) {
            return Evaluation(
                compatible = true,
                changed = true,
                safeTitleUpgrades = 0,
                appendedChapters = 0
            )
        }

        if (candidate.size >= persisted.size) {
            var safeTitleUpgrades = 0
            var refreshedRoutes = 0
            var fastPathCompatible = true
            for (index in persisted.indices) {
                val current = persisted[index]
                val incoming = candidate[index]
                if (current.link != incoming.link) {
                    if (!sameStableRoute(current.link, incoming.link)) {
                        fastPathCompatible = false
                        break
                    }
                    refreshedRoutes += 1
                }
                val currentTitle = current.title.orEmpty()
                val incomingTitle = incoming.title.orEmpty()
                if (currentTitle == incomingTitle) continue
                if (!isCompatibleTitleChange(currentTitle, incomingTitle)) {
                    fastPathCompatible = false
                    break
                }
                safeTitleUpgrades += 1
            }
            if (fastPathCompatible) {
                val appended = candidate.size - persisted.size
                return Evaluation(
                    compatible = true,
                    changed = safeTitleUpgrades > 0 || appended > 0 || refreshedRoutes > 0,
                    safeTitleUpgrades = safeTitleUpgrades,
                    appendedChapters = appended,
                    refreshedRoutes = refreshedRoutes
                )
            }
        }

        return evaluateStructuralRealignment(persisted, candidate) ?: rejected()
    }

    private fun evaluateStructuralRealignment(
        persisted: List<BookChapterBean>,
        candidate: List<BookChapterBean>
    ): Evaluation? {
        if (persisted.size < MIN_STRUCTURAL_REALIGN_CHAPTERS) return null
        val minCandidateSize = (persisted.size * 0.85).toInt().coerceAtLeast(1)
        if (candidate.size < minCandidateSize) return null

        val persistedPayloads = persisted.map { chapter ->
            decodeRoute(chapter.link) ?: return null
        }
        val candidatePayloads = candidate.map { chapter ->
            decodeRoute(chapter.link) ?: return null
        }
        val expectedStableKey = stableKeyForPayload(persistedPayloads.first())
        if (persistedPayloads.any { stableKeyForPayload(it) != expectedStableKey } ||
            candidatePayloads.any { stableKeyForPayload(it) != expectedStableKey }
        ) {
            return null
        }

        val candidateTitleByUrl = HashMap<String, String>(candidatePayloads.size)
        candidatePayloads.forEachIndexed { index, payload ->
            val url = payload.chapterUrl.trim()
            if (url.isNotBlank()) {
                candidateTitleByUrl.putIfAbsent(url, candidate[index].title.orEmpty().trim())
            }
        }
        persisted.indices.forEach { pIdx ->
            val persistedUrl = persistedPayloads[pIdx].chapterUrl.trim()
            val candidateTitle = candidateTitleByUrl[persistedUrl]
            if (candidateTitle != null && !isCompatibleTitleChange(persisted[pIdx].title.orEmpty().trim(), candidateTitle)) {
                return null
            }
        }

        var searchFrom = 0
        var matchedCount = 0
        var safeTitleUpgrades = 0
        var refreshedRoutes = 0
        var lastMatchedCandidateIdx = -1
        persisted.indices.forEach { pIdx ->
            val current = persisted[pIdx]
            val currentTitle = current.title.orEmpty().trim()
            val currentUrl = persistedPayloads[pIdx].chapterUrl.trim()

            var matchedCandidateIdx = -1
            for (cIdx in searchFrom until candidate.size) {
                if (candidatePayloads[cIdx].chapterUrl.trim() == currentUrl) {
                    val incomingTitle = candidate[cIdx].title.orEmpty().trim()
                    if (isCompatibleTitleChange(currentTitle, incomingTitle)) {
                        matchedCandidateIdx = cIdx
                    }
                    break
                }
            }
            if (matchedCandidateIdx < 0 && currentTitle.isNotBlank()) {
                for (cIdx in searchFrom until candidate.size) {
                    if (candidate[cIdx].title.orEmpty().trim() == currentTitle) {
                        matchedCandidateIdx = cIdx
                        break
                    }
                }
            }
            if (matchedCandidateIdx < 0) return@forEach

            matchedCount += 1
            lastMatchedCandidateIdx = matchedCandidateIdx
            searchFrom = matchedCandidateIdx + 1
            if (current.link != candidate[matchedCandidateIdx].link) {
                refreshedRoutes += 1
            }
            if (currentTitle != candidate[matchedCandidateIdx].title.orEmpty().trim()) {
                safeTitleUpgrades += 1
            }
        }

        if (matchedCount.toDouble() / persisted.size < 0.80) return null
        val deleted = persisted.size - matchedCount
        val maxDeleted = (persisted.size * 0.15).toInt().coerceAtLeast(1)
        if (deleted > maxDeleted) return null
        val insertedBeforeTail = (lastMatchedCandidateIdx + 1) - matchedCount
        val maxInsertedBeforeTail = (persisted.size * 0.15).toInt().coerceAtLeast(2)
        if (insertedBeforeTail > maxInsertedBeforeTail) return null

        return Evaluation(
            compatible = true,
            changed = true,
            safeTitleUpgrades = safeTitleUpgrades,
            appendedChapters = (candidate.size - persisted.size).coerceAtLeast(0),
            refreshedRoutes = refreshedRoutes,
            structuralRealigned = true
        )
    }

    private fun isCompatibleTitleChange(currentTitle: String, incomingTitle: String): Boolean {
        if (currentTitle == incomingTitle) return true
        if (titleEnricher.isSafeTitleUpgrade(currentTitle, incomingTitle)) return true
        return isPlaceholderOrBareOrdinalUpgrade(currentTitle, incomingTitle)
    }

    private fun isPlaceholderOrBareOrdinalUpgrade(
        currentTitle: String,
        incomingTitle: String
    ): Boolean {
        val currentTrimmed = currentTitle.trim()
        val incomingTrimmed = incomingTitle.trim()
        if (incomingTrimmed.isBlank()) return false
        if (currentTrimmed.isBlank() || currentTrimmed in PLACEHOLDER_TITLES) return true
        val currentNormalized = chapterNormalizer.normalize(currentTrimmed)
        val incomingNormalized = chapterNormalizer.normalize(incomingTrimmed)
        if (currentNormalized.ordinal == null || currentNormalized.ordinal != incomingNormalized.ordinal) {
            return false
        }
        return BARE_ORDINAL_TITLE.matches(currentNormalized.displayTitle.trim()) &&
            !BARE_ORDINAL_TITLE.matches(incomingNormalized.displayTitle.trim())
    }

    private fun decodeRoute(link: String?): SourceEngineBookRoute.ChapterPayload? {
        if (link == null || !SourceEngineBookRoute.isChapterId(link)) return null
        return runCatching { SourceEngineBookRoute.decodeChapterId(link) }.getOrNull()
    }

    private fun stableKeyForPayload(payload: SourceEngineBookRoute.ChapterPayload): String {
        return payload.sourceUrl.trim() + "\n" + payload.bookUrl.trim()
    }

    /**
     * Two encoded source-engine chapter routes are the same catalog row when they point at the
     * same source and the same book page. The encoded payload also carries book-level metadata
     * (lastChapter, intro, cover, kind) that changes whenever the source publishes a new
     * chapter, so raw link equality would reject every refreshed catalog of an updating book.
     * Position is already enforced by the caller's index-aligned comparison, and title changes
     * are governed by the safe-title-upgrade rule.
     */
    private fun sameStableRoute(persistedLink: String?, incomingLink: String?): Boolean {
        val persistedRoute = stableRouteKey(persistedLink) ?: return false
        return persistedRoute == stableRouteKey(incomingLink)
    }

    private fun stableRouteKey(link: String?): String? {
        val payload = decodeRoute(link) ?: return null
        return stableKeyForPayload(payload)
    }

    fun canReplacePersistedCatalog(
        persisted: List<BookChapterBean>,
        candidate: List<BookChapterBean>
    ): Boolean = evaluate(persisted, candidate).compatible

    fun shouldPromote(
        current: List<BookChapterBean>,
        refreshed: List<BookChapterBean>
    ): Boolean {
        val evaluation = evaluate(current, refreshed)
        return evaluation.compatible && evaluation.changed
    }

    private fun hasStableUniqueRoutes(chapters: List<BookChapterBean>): Boolean {
        val routes = chapters.map { chapter -> chapter.link?.takeIf(String::isNotBlank) ?: return false }
        return routes.toSet().size == routes.size
    }

    private fun rejected(): Evaluation {
        return Evaluation(
            compatible = false,
            changed = false,
            safeTitleUpgrades = 0,
            appendedChapters = 0
        )
    }
}
