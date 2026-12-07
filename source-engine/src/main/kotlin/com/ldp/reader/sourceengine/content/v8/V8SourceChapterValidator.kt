package com.ldp.reader.sourceengine.content.v8

import java.security.MessageDigest
import kotlin.math.abs

class V8SourceChapterValidator(
    private val semanticModel: V8SemanticModel,
    private val config: V8PsbmtConfig = V8PsbmtConfig()
) {
    private val detector = V8PsbmtDetector(config, semanticModel)
    private val semanticCacheStatsProvider = semanticModel as? V8SemanticCacheStatsProvider
    private val qualityGate = V8ChapterQualityGate()

    fun validate(request: V8SourceRunRequest): V8SourceRunResult {
        val startedAtMs = System.currentTimeMillis()
        request.diagnosticSink.record(
            v8DiagnosticLine(
                "v8.run.start",
                "title" to request.title,
                "author" to request.author,
                "source" to request.sourceKey,
                "chapters" to request.chapters.size,
                "markable" to request.markableChapterIndexes.orEmpty().size
            )
        )

        val sorted = request.chapters.sortedBy { chapter -> chapter.index }
        val semanticStatsBefore = semanticCacheStatsProvider?.cacheStats()
        val qualityStartedAtMs = System.currentTimeMillis()
        val qualityByIndex = sorted.associate { chapter -> chapter.index to qualityGate.inspect(chapter) }
        val qualityMs = System.currentTimeMillis() - qualityStartedAtMs
        val markableIndexes = request.markableChapterIndexes ?: sorted.map { chapter -> chapter.index }.toSet()
        val rawReferences = sorted.filter { chapter ->
            chapter.index in request.contextChapterIndexes &&
                qualityByIndex.getValue(chapter.index).usableForStory
        }
        val consistentReferences = if (rawReferences.size >= 4) {
            V8BookCastProfile.filterConsistentReferences(
                chapters = rawReferences,
                minKeep = maxOf(config.minReferenceChapters, rawReferences.size - 2),
                bookTitle = request.title
            )
        } else {
            rawReferences
        }
        val referenceChapters = if (consistentReferences.size > config.minReferenceChapters) {
            val cleanedSlices = consistentReferences.map { chapter ->
                detector.cleanBody(chapter.content, chapter.title).take(2_500)
            }
            val dedupedSlices = V8SalientNgramProfile.deduplicateNearDuplicateTexts(
                texts = cleanedSlices,
                minKeep = config.minReferenceChapters,
                similarityThreshold = 0.90,
                maxChars = 2_500
            )
            if (dedupedSlices.size == cleanedSlices.size) {
                consistentReferences
            } else {
                var ptr = 0
                consistentReferences.filterIndexed { index, _ ->
                    if (ptr < dedupedSlices.size && cleanedSlices[index] == dedupedSlices[ptr]) {
                        ptr += 1
                        true
                    } else {
                        false
                    }
                }
            }
        } else {
            consistentReferences
        }
        val cleanedRefTexts = referenceChapters.map { chapter ->
            detector.cleanBody(chapter.content, chapter.title).take(config.maxReferenceCharsPerChapter)
        }.filter { text -> text.length >= config.minReferenceChapterChars }
            .ifEmpty { referenceChapters.map { it.content } }
        val baseCast = if (referenceChapters.size >= 2) {
            V8BookCastProfile.build(
                referenceTexts = referenceChapters.map { chapter -> chapter.content },
                bookTitle = request.title,
                referenceTitles = referenceChapters.map { chapter -> chapter.title }
            ).takeIf { profile -> profile.reliable }
        } else {
            null
        }
        val baseBigram = if (cleanedRefTexts.size >= 2) V8BigramProfile.build(cleanedRefTexts) else null
        val baseSalient = if (cleanedRefTexts.size >= 2) V8SalientNgramProfile.build(cleanedRefTexts) else null
        val baseWorld = if (cleanedRefTexts.size >= 2) {
            val knownCastNames = baseCast?.members?.mapTo(HashSet(baseCast.members.size * 2)) { it.name }.orEmpty()
            V8WorldFingerprint.build(cleanedRefTexts, knownCastNames)
        } else {
            null
        }
        val baseNarration = if (cleanedRefTexts.isNotEmpty()) V8NarrationStyle.combine(cleanedRefTexts) else null
        if (baseCast != null) {
            request.diagnosticSink.record(
                v8DiagnosticLine(
                    "v8.cast",
                    "source" to request.sourceKey,
                    "refs" to referenceChapters.size,
                    "refHitRatio" to "%.3f".format(baseCast.referenceHitRatio),
                    "protags" to baseCast.protagonists.joinToString(",") { it.name },
                    "supporting" to baseCast.supporting.take(5).joinToString(",") { it.name }
                )
            )
        }

        val duplicateMatchesByIndex = detectExactDuplicates(sorted, qualityByIndex, markableIndexes)
        val sortedByIndex = sorted.associateBy { chapter -> chapter.index }
        val marks = ArrayList<V8ChapterMarkResult>()
        var detectorMs = 0L
        var detectorCacheHits = 0

        sorted.forEach { chapter ->
            val quality = qualityByIndex.getValue(chapter.index)
            if (chapter.index !in markableIndexes) {
                return@forEach
            }

            val duplicateMatch = duplicateMatchesByIndex[chapter.index]
            val mark = when {
                !quality.usableForStory -> qualityMark(chapter, quality)
                duplicateMatch != null -> duplicateMark(chapter, quality, duplicateMatch)
                else -> {
                    val chosenReferences = selectEvenlySpacedReferences(
                        referencesForChapter(chapter, referenceChapters),
                        config.maxReferenceChapters
                    )
                    val next = sorted
                        .asSequence()
                        .filter { candidate -> candidate.index > chapter.index }
                        .take(config.maxFutureChapters)
                        .toList()
                    val detectorStartedAtMs = System.currentTimeMillis()
                    val result = detector.detect(
                        V8PsbmtInput(
                            previousChapters = chosenReferences.map { previous ->
                                V8ChapterContext(previous.index, previous.title, previous.content)
                            },
                            current = V8ChapterContext(chapter.index, chapter.title, chapter.content),
                            nextChapters = next.map { future ->
                                V8ChapterContext(future.index, future.title, future.content)
                            },
                            castProfileOverride = baseCast,
                            bigramProfileOverride = baseBigram,
                            salientProfileOverride = baseSalient,
                            worldFingerprintOverride = baseWorld,
                            narrationStyleOverride = baseNarration,
                            allReferenceTexts = cleanedRefTexts
                        )
                    )
                    detectorMs += System.currentTimeMillis() - detectorStartedAtMs
                    if (result.cacheHit) detectorCacheHits += 1
                    val castTags = castMarkTags(baseCast, chapter.content)
                    resultMark(chapter, quality, result, castTags)
                }
            }

            marks.add(mark)
        }

        var activeCast = baseCast
        if (baseCast != null) {
            val bridgedResult = runCoOccurrenceBridgePass(
                marks = marks,
                sorted = sorted,
                sortedByIndex = sortedByIndex,
                qualityByIndex = qualityByIndex,
                duplicateMatchesByIndex = duplicateMatchesByIndex,
                referenceChapters = referenceChapters,
                cleanedRefTexts = cleanedRefTexts,
                baseCast = baseCast,
                baseBigram = baseBigram,
                baseSalient = baseSalient,
                baseWorld = baseWorld,
                baseNarration = baseNarration,
                detectorMsAccumulator = { elapsed -> detectorMs += elapsed },
                cacheHitAccumulator = { detectorCacheHits += 1 }
            )
            if (bridgedResult != null) {
                activeCast = bridgedResult
            }
        }

        applyDualClusterTailRefinement(
            marks = marks,
            sortedByIndex = sortedByIndex,
            qualityByIndex = qualityByIndex,
            referenceChapters = referenceChapters,
            cleanedRefTexts = cleanedRefTexts,
            activeCast = activeCast
        )

        val stabilizeStartedAtMs = System.currentTimeMillis()
        val stableMarks = V8TailBoundarySelector.stabilize(marks)
        val stabilizeMs = System.currentTimeMillis() - stabilizeStartedAtMs
        stableMarks
            .filter { mark -> mark.state != V8ChapterMarkState.NORMAL }
            .forEach { mark ->
                request.diagnosticSink.record(
                    v8DiagnosticLine(
                        "v8.mark.abnormal",
                        "source" to request.sourceKey,
                        "chapter" to mark.chapterIndex,
                        "state" to mark.state,
                        "confidence" to "%.3f".format(mark.confidence),
                        "suggestion" to mark.suggestionState
                    )
                )
            }

        val counts = stableMarks.groupingBy { mark -> mark.state }.eachCount()
        val semanticStats = semanticStatsBefore?.let { before ->
            semanticCacheStatsProvider?.cacheStats()?.deltaSince(before)
        }
        val result = V8SourceRunResult(
            title = request.title,
            author = request.author,
            sourceKey = request.sourceKey,
            marks = stableMarks,
            planningMarks = marks
        )
        val totalMs = System.currentTimeMillis() - startedAtMs
        request.diagnosticSink.record(
            v8DiagnosticLine(
                "v8.perf",
                "source" to request.sourceKey,
                "qualityMs" to qualityMs,
                "detectorMs" to detectorMs,
                "cacheHits" to detectorCacheHits,
                "stabilizeMs" to stabilizeMs,
                "memHits" to semanticStats?.memoryHits,
                "diskHits" to semanticStats?.diskHits,
                "onnxRuns" to semanticStats?.onnxRuns,
                "diskWrites" to semanticStats?.diskWrites,
                "diskMigrations" to semanticStats?.diskMigrations,
                "diskEvictions" to semanticStats?.diskEvictions,
                "memoryEntries" to semanticStats?.memoryEntries,
                "memoryValueKiB" to semanticStats?.memoryValueBytes?.div(1024L),
                "ms" to totalMs
            )
        )
        request.diagnosticSink.record(
            v8DiagnosticLine(
                "v8.mark.finish",
                "source" to request.sourceKey,
                "normal" to (counts[V8ChapterMarkState.NORMAL] ?: 0),
                "wrong" to (counts[V8ChapterMarkState.WRONG] ?: 0),
                "nonStory" to (counts[V8ChapterMarkState.NON_STORY] ?: 0),
                "badExtraction" to (counts[V8ChapterMarkState.BAD_EXTRACTION] ?: 0),
                "inconclusive" to (counts[V8ChapterMarkState.INCONCLUSIVE] ?: 0),
                "latestObserved" to result.latestObservedOrdinal,
                "latestNormal" to result.latestNormalOrdinal,
                "badTail" to result.firstBadTailOrdinal,
                "qualityMs" to qualityMs,
                "detectorMs" to detectorMs,
                "detectorCacheHits" to detectorCacheHits,
                "stabilizeMs" to stabilizeMs,
                "semanticMemoryHits" to semanticStats?.memoryHits,
                "semanticDiskHits" to semanticStats?.diskHits,
                "semanticOnnxRuns" to semanticStats?.onnxRuns,
                "semanticDiskWrites" to semanticStats?.diskWrites,
                "semanticDiskMigrations" to semanticStats?.diskMigrations,
                "semanticDiskEvictions" to semanticStats?.diskEvictions,
                "semanticMemoryEntries" to semanticStats?.memoryEntries,
                "semanticMemoryValueKiB" to semanticStats?.memoryValueBytes?.div(1024L),
                "ms" to totalMs
            )
        )
        return result
    }

    private fun selectEvenlySpacedReferences(
        references: List<V8ChapterInput>,
        maxCount: Int
    ): List<V8ChapterInput> {
        if (maxCount <= 0) return emptyList()
        if (references.size <= maxCount) return references
        if (maxCount == 1) return listOf(references.first())
        val last = references.size - 1
        return (0 until maxCount).map { idx ->
            references[((last.toLong() * idx) / (maxCount - 1)).toInt()]
        }
    }

    private fun referencesForChapter(
        chapter: V8ChapterInput,
        referenceChapters: List<V8ChapterInput>
    ): List<V8ChapterInput> {
        val preceding = referenceChapters.filter { previous -> previous.index < chapter.index }
        if (preceding.size >= config.minReferenceChapters || referenceChapters.size < config.minReferenceChapters) {
            return preceding
        }
        return referenceChapters
            .filter { candidate -> candidate.index != chapter.index }
            .sortedBy { candidate -> abs(candidate.index - chapter.index) }
            .take(config.maxReferenceChapters)
            .sortedBy { candidate -> candidate.index }
    }

    private fun detectExactDuplicates(
        sorted: List<V8ChapterInput>,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        markableIndexes: Set<Int>
    ): Map<Int, DuplicateMatch> {
        val firstIndexByDigest = HashMap<String, Int>(sorted.size)
        val firstIndexBySuffixDigest = HashMap<String, Int>(sorted.size)
        val duplicates = HashMap<Int, DuplicateMatch>()
        sorted.forEach { chapter ->
            if (!qualityByIndex.getValue(chapter.index).usableForStory) return@forEach
            val compact = normalizeForDuplicateCheck(chapter.content)
            if (compact.length < MIN_DUPLICATE_COMPACT_CHARS) return@forEach
            if (v8RepeatedNgramRatio(chapter.content.take(2_000)) >= MAX_DUPLICATE_SELF_REPEAT_RATIO) return@forEach
            val fullDigest = md5Hex(compact)
            val earlierFull = firstIndexByDigest[fullDigest]
            if (earlierFull == null) {
                firstIndexByDigest[fullDigest] = chapter.index
            } else if (earlierFull < chapter.index && chapter.index in markableIndexes) {
                duplicates[chapter.index] = DuplicateMatch(earlierFull, suffixOnly = false)
            }
            val suffixDigest = md5Hex(compact.takeLast(DUPLICATE_SUFFIX_COMPACT_CHARS))
            val earlierSuffix = firstIndexBySuffixDigest[suffixDigest]
            if (earlierSuffix == null) {
                firstIndexBySuffixDigest[suffixDigest] = chapter.index
            } else if (earlierSuffix < chapter.index &&
                chapter.index in markableIndexes &&
                chapter.index !in duplicates
            ) {
                duplicates[chapter.index] = DuplicateMatch(earlierSuffix, suffixOnly = true)
            }
        }
        return duplicates
    }

    private fun normalizeForDuplicateCheck(content: String): String {
        val sb = StringBuilder(content.length)
        content.forEach { ch ->
            if (ch in '\u4e00'..'\u9fff' || ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9') {
                sb.append(ch.lowercaseChar())
            }
        }
        return sb.toString()
    }

    private fun md5Hex(value: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun castMarkTags(castProfile: V8BookCastProfile?, content: String): List<String> {
        if (castProfile == null || !castProfile.reliable) return emptyList()
        val match = castProfile.match(content)
        return when {
            match.ownScore == 0.0 -> listOf(V8TailBoundarySelector.OWN_CAST_ZERO_REASON)
            match.protagonistHits >= 1 &&
                match.ownScore >= config.castProtectMinOwnScore &&
                castProfile.hasBodyOwnCast(content) -> listOf(V8TailBoundarySelector.OWN_CAST_CLEAN_REASON)
            else -> emptyList()
        }
    }

    private fun runCoOccurrenceBridgePass(
        marks: MutableList<V8ChapterMarkResult>,
        sorted: List<V8ChapterInput>,
        sortedByIndex: Map<Int, V8ChapterInput>,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        duplicateMatchesByIndex: Map<Int, DuplicateMatch>,
        referenceChapters: List<V8ChapterInput>,
        cleanedRefTexts: List<String>,
        baseCast: V8BookCastProfile,
        baseBigram: V8BigramProfile?,
        baseSalient: V8SalientNgramProfile?,
        baseWorld: V8WorldFingerprint?,
        baseNarration: V8NarrationStyle?,
        detectorMsAccumulator: (Long) -> Unit,
        cacheHitAccumulator: () -> Unit
    ): V8BookCastProfile? {
        fun rerunRescue(
            bridged: V8BookCastProfile.BridgedCastResult
        ): Boolean {
            var changed = false
            for (i in marks.indices) {
                val mark = marks[i]
                if (mark.state != V8ChapterMarkState.WRONG && mark.state != V8ChapterMarkState.INCONCLUSIVE) continue
                if (duplicateMatchesByIndex.containsKey(mark.chapterIndex)) continue
                val chapter = sortedByIndex[mark.chapterIndex] ?: continue
                val quality = qualityByIndex[chapter.index] ?: continue
                if (!quality.usableForStory) continue
                if (!bridged.canRescueChapter(chapter.index, chapter.content)) continue

                val chosenReferences = selectEvenlySpacedReferences(
                    referencesForChapter(chapter, referenceChapters),
                    config.maxReferenceChapters
                )
                val next = sorted
                    .asSequence()
                    .filter { candidate -> candidate.index > chapter.index }
                    .take(config.maxFutureChapters)
                    .toList()
                val startedAt = System.currentTimeMillis()
                val rerun = detector.detect(
                    V8PsbmtInput(
                        previousChapters = chosenReferences.map { previous ->
                            V8ChapterContext(previous.index, previous.title, previous.content)
                        },
                        current = V8ChapterContext(chapter.index, chapter.title, chapter.content),
                        nextChapters = next.map { future ->
                            V8ChapterContext(future.index, future.title, future.content)
                        },
                        castProfileOverride = bridged.profile,
                        bigramProfileOverride = baseBigram,
                        salientProfileOverride = baseSalient,
                        worldFingerprintOverride = baseWorld,
                        narrationStyleOverride = baseNarration,
                        allReferenceTexts = cleanedRefTexts
                    )
                )
                detectorMsAccumulator(System.currentTimeMillis() - startedAt)
                if (rerun.cacheHit) cacheHitAccumulator()
                if (rerun.status == V8PsbmtStatus.NORMAL ||
                    (mark.state == V8ChapterMarkState.WRONG && rerun.status == V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED)
                ) {
                    val updatedTags = castMarkTags(bridged.profile, chapter.content) + "v8 castBridged=true"
                    marks[i] = resultMark(chapter, quality, rerun, updatedTags)
                    changed = true
                }
            }
            return changed
        }

        // Hop 1: strict own-cast clean NORMAL anchors
        val hop1CleanPairs = marks.mapNotNull { mark ->
            if (mark.state != V8ChapterMarkState.NORMAL) return@mapNotNull null
            val chapter = sortedByIndex[mark.chapterIndex] ?: return@mapNotNull null
            if (!baseCast.hasBodyOwnCast(chapter.content)) return@mapNotNull null
            chapter.index to chapter.content
        }
        if (hop1CleanPairs.isEmpty()) return null
        val hop1 = baseCast.discoverBridgedNames(hop1CleanPairs, allowAssociatedAnchors = false)
        if (hop1.profile.members.size <= baseCast.members.size) return null

        val hop1Changed = rerunRescue(hop1)
        var latestProfile = hop1.profile

        // Hop 2 (bounded 2-hop): allow clean NORMAL chapters verified by Hop-1 aliases to bridge one more hop
        val hop2CleanPairs = marks.mapNotNull { mark ->
            if (mark.state != V8ChapterMarkState.NORMAL) return@mapNotNull null
            val chapter = sortedByIndex[mark.chapterIndex] ?: return@mapNotNull null
            val tailMatch = hop1.profile.match(hop1.profile.tailSliceForOwnershipCheck(chapter.content))
            val ok = hop1.profile.hasBodyOwnCast(chapter.content) ||
                (tailMatch.associatedHits >= 1 && tailMatch.foreignLeadScore < 5.5)
            if (!ok) return@mapNotNull null
            chapter.index to chapter.content
        }
        val hop2 = hop1.profile.discoverBridgedNames(hop2CleanPairs, allowAssociatedAnchors = true)
        var hop2Changed = false
        if (hop2.profile.members.size > hop1.profile.members.size) {
            hop2Changed = rerunRescue(hop2)
            if (hop2Changed) latestProfile = hop2.profile
        }
        return if (hop1Changed || hop2Changed) latestProfile else null
    }

    private fun applyDualClusterTailRefinement(
        marks: MutableList<V8ChapterMarkResult>,
        sortedByIndex: Map<Int, V8ChapterInput>,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        referenceChapters: List<V8ChapterInput>,
        cleanedRefTexts: List<String>,
        activeCast: V8BookCastProfile?
    ) {
        val badStoryMarks = marks
            .asSequence()
            .filter { mark ->
                (mark.state.isBadForTail || mark.isTailClusterSuspectReason()) &&
                    qualityByIndex[mark.chapterIndex]?.usableForStory == true
            }
            .sortedBy { mark -> mark.chapterIndex }
            .toList()
        if (badStoryMarks.size < 2) return

        val clusterMarks = ArrayList<V8ChapterMarkResult>()
        clusterMarks.add(badStoryMarks.last())
        for (idx in badStoryMarks.lastIndex - 1 downTo 0) {
            val prevMark = badStoryMarks[idx]
            val earliestSoFar = clusterMarks.last()
            if (earliestSoFar.chapterIndex - prevMark.chapterIndex <= TAIL_CLUSTER_MAX_GAP) {
                clusterMarks.add(prevMark)
            } else {
                break
            }
        }
        clusterMarks.reverse()
        if (clusterMarks.size < 2) return
        if (clusterMarks.none { mark -> mark.state.isBadForTail }) return

        val earliestClusterIndex = clusterMarks.first().chapterIndex
        val clusterSuffixTexts = clusterMarks.mapNotNull { mark ->
            sortedByIndex[mark.chapterIndex]?.content?.let { content -> extractBadTailSuffix(content, mark) }
        }
        if (clusterSuffixTexts.size < 2) return

        val rawBadTailCast = V8BookCastProfile.build(
            referenceTexts = clusterSuffixTexts,
            referenceTitles = clusterMarks.map { mark -> mark.chapterTitle }
        )
        val badTailCast = if (activeCast != null) rawBadTailCast.subtractKnown(activeCast) else rawBadTailCast
        val refBigram = V8BigramProfile.build(cleanedRefTexts)
        val badTailBigram = V8BigramProfile.build(clusterSuffixTexts)
        val refSalient = V8SalientNgramProfile.build(cleanedRefTexts)
        val badTailSalient = V8SalientNgramProfile.build(clusterSuffixTexts)
        val activeCastNames = activeCast?.members?.mapTo(HashSet(activeCast.members.size * 2)) { it.name }.orEmpty()
        val refWorld = V8WorldFingerprint.build(cleanedRefTexts, activeCastNames)
        val badTailWorld = V8WorldFingerprint.build(clusterSuffixTexts, activeCastNames)

        val bgeModel = semanticModel as? V8BgeSemanticModel
        val refVectors = if (bgeModel != null) {
            selectEvenlySpacedReferences(referenceChapters, config.maxReferenceChapters).flatMap { chapter ->
                v8SlidingWindows(chapter.content.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
                    .map { window -> bgeModel.embed(window) }
            }
        } else {
            emptyList()
        }
        val badTailVectors = if (bgeModel != null) {
            clusterSuffixTexts.takeLast(4).flatMap { content ->
                v8SlidingWindows(content.take(2_800), config.windowSize, config.windowStride, config.minWindowChars)
                    .map { window -> bgeModel.embed(window) }
            }
        } else {
            emptyList()
        }

        for (i in marks.indices) {
            val mark = marks[i]
            if (mark.chapterIndex < earliestClusterIndex - 2) continue
            if (mark.state != V8ChapterMarkState.NORMAL && mark.state != V8ChapterMarkState.INCONCLUSIVE) continue
            if (mark.reasons.any { reason -> reason.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON }) continue
            if (qualityByIndex[mark.chapterIndex]?.usableForStory != true) continue
            val chapter = sortedByIndex[mark.chapterIndex] ?: continue
            val tailSlice = if (chapter.content.length > 800) {
                chapter.content.substring((chapter.content.length * 55) / 100)
            } else {
                chapter.content
            }

            val ownZero = activeCast == null || activeCast.match(tailSlice).ownScore == 0.0
            if (!ownZero) continue

            val additions = ArrayList<String>(5)
            if (badTailCast.members.isNotEmpty() && badTailCast.match(tailSlice).ownScore >= DUAL_CAST_MIN_SCORE) {
                additions.add(V8TailBoundarySelector.DUAL_CAST_BAD_TAIL_REASON)
            }
            if (refBigram.reliable &&
                badTailBigram.referenceCount >= 2 &&
                badTailBigram.cosine(tailSlice) - refBigram.cosine(tailSlice) >= DUAL_BIGRAM_MARGIN
            ) {
                additions.add(V8TailBoundarySelector.DUAL_BIGRAM_BAD_TAIL_REASON)
            }
            if (refSalient.reliable && badTailSalient.reliable) {
                val tailSalRef = refSalient.score(tailSlice)
                val tailSalBad = badTailSalient.score(tailSlice)
                if ((tailSalBad.rawCos - tailSalRef.rawCos >= DUAL_SALIENT_RAW_MARGIN) ||
                    (tailSalBad.ratio - tailSalRef.ratio >= DUAL_SALIENT_RATIO_MARGIN && tailSalRef.ratio < 0.55)
                ) {
                    additions.add(V8TailBoundarySelector.DUAL_SALIENT_BAD_TAIL_REASON)
                }
            }
            val refWorldTail = refWorld.match(tailSlice)
            val badWorldTail = badTailWorld.match(tailSlice)
            if (refWorldTail.ownWorldScore == 0.0 &&
                (refWorldTail.foreignWorldAllScore >= DUAL_WORLD_FOREIGN_MIN ||
                    badWorldTail.ownWorldScore >= DUAL_WORLD_OWN_MIN)
            ) {
                additions.add(V8TailBoundarySelector.DUAL_WORLD_BAD_TAIL_REASON)
            }
            if (bgeModel != null && refVectors.isNotEmpty() && badTailVectors.isNotEmpty()) {
                val chapterWindows = v8SlidingWindows(
                    chapter.content.take(2_800),
                    config.windowSize,
                    config.windowStride,
                    config.minWindowChars
                )
                if (chapterWindows.isNotEmpty()) {
                    val chapterVectors = chapterWindows.map { window -> bgeModel.embed(window) }
                    val refScore = v8Median(chapterVectors.map { vec -> v8TopCosineMeanSimple(vec, refVectors, 4) })
                    val badScore = v8Median(chapterVectors.map { vec -> v8TopCosineMeanSimple(vec, badTailVectors, 4) })
                    if (badScore - refScore >= DUAL_SEMANTIC_MARGIN) {
                        additions.add(V8TailBoundarySelector.DUAL_SEMANTIC_BAD_TAIL_REASON)
                    }
                }
            }
            if (additions.isNotEmpty()) {
                marks[i] = mark.copy(reasons = (mark.reasons + additions).take(12))
            }
        }
    }

    private fun extractBadTailSuffix(content: String, mark: V8ChapterMarkResult): String {
        val header = mark.reasons.firstOrNull().orEmpty()
        val offset = OFFSET_REGEX.find(header)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (offset != null && offset > 0 && content.length - offset >= 300) {
            return content.substring(offset)
        }
        return if (content.length > 800) content.substring(content.length / 2) else content
    }

    private fun v8TopCosineMeanSimple(
        vector: V8SparseVector,
        candidates: List<V8SparseVector>,
        limit: Int
    ): Double {
        return v8TopMeanBounded(DoubleArray(candidates.size) { index -> v8Cosine(vector, candidates[index]) }, limit)
    }

    private fun V8ChapterMarkResult.isTailClusterSuspectReason(): Boolean {
        return state == V8ChapterMarkState.INCONCLUSIVE &&
            reasons.any { reason ->
                reason.contains("status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED}") &&
                    (reason.contains("type=${V8PsbmtType.POSSIBLE_TAIL_CLUSTER}") ||
                        reason.contains("type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT}"))
            }
    }

    private fun duplicateMark(
        chapter: V8ChapterInput,
        quality: V8ChapterQualityResult,
        match: DuplicateMatch
    ): V8ChapterMarkResult {
        val dupTag = if (match.suffixOnly) {
            "v8 duplicateSuffixOf=${match.earlierChapterIndex}"
        } else {
            "v8 duplicateChapterOf=${match.earlierChapterIndex}"
        }
        return V8ChapterMarkResult(
            chapterIndex = chapter.index,
            chapterTitle = chapter.title,
            state = V8ChapterMarkState.WRONG,
            confidence = if (match.suffixOnly) 0.90 else 0.95,
            qualityType = quality.type,
            suggestionState = V8NovelStateOutputType.POLLUTED_SUFFIX,
            action = V8CleanAction.MARK_ONLY,
            reasons = listOf(
                "v8 status=${V8PsbmtStatus.WRONG_CONFIRMED} type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT} offset=null",
                dupTag,
                "v8 dualStrongWrong=true"
            )
        )
    }

    private data class DuplicateMatch(
        val earlierChapterIndex: Int,
        val suffixOnly: Boolean
    )

    private fun qualityMark(chapter: V8ChapterInput, quality: V8ChapterQualityResult): V8ChapterMarkResult {
        val state = when (quality.type) {
            V8ChapterQualityType.NON_STORY -> V8ChapterMarkState.NON_STORY
            V8ChapterQualityType.BAD_EXTRACTION -> V8ChapterMarkState.BAD_EXTRACTION
            V8ChapterQualityType.TOO_SHORT_UNCERTAIN,
            V8ChapterQualityType.MIXED_EXTRACTION_UNCERTAIN -> V8ChapterMarkState.INCONCLUSIVE
            V8ChapterQualityType.CLEAN_STORY,
            V8ChapterQualityType.CLEAN_WITH_TRIM -> V8ChapterMarkState.NORMAL
        }
        return V8ChapterMarkResult(
            chapterIndex = chapter.index,
            chapterTitle = chapter.title,
            state = state,
            confidence = quality.confidence,
            qualityType = quality.type,
            suggestionState = when (state) {
                V8ChapterMarkState.NON_STORY -> V8NovelStateOutputType.NON_STORY
                V8ChapterMarkState.BAD_EXTRACTION -> V8NovelStateOutputType.BAD_EXTRACTION
                V8ChapterMarkState.INCONCLUSIVE -> V8NovelStateOutputType.UNCERTAIN
                else -> V8NovelStateOutputType.NORMAL
            },
            action = if (state == V8ChapterMarkState.NORMAL) V8CleanAction.KEEP else V8CleanAction.MARK_ONLY,
            reasons = quality.reasons.take(12)
        )
    }

    private fun resultMark(
        chapter: V8ChapterInput,
        quality: V8ChapterQualityResult,
        result: V8PsbmtResult,
        extraReasons: List<String> = emptyList()
    ): V8ChapterMarkResult {
        val state = when (result.status) {
            V8PsbmtStatus.NORMAL -> V8ChapterMarkState.NORMAL
            V8PsbmtStatus.WRONG_CONFIRMED -> V8ChapterMarkState.WRONG
            V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED,
            V8PsbmtStatus.INSUFFICIENT_CONTEXT,
            V8PsbmtStatus.SOURCE_QUALITY_PROBLEM -> V8ChapterMarkState.INCONCLUSIVE
        }
        return V8ChapterMarkResult(
            chapterIndex = chapter.index,
            chapterTitle = chapter.title,
            state = state,
            confidence = result.confidence,
            qualityType = quality.type,
            suggestionState = when (state) {
                V8ChapterMarkState.NORMAL -> V8NovelStateOutputType.NORMAL
                V8ChapterMarkState.WRONG -> V8NovelStateOutputType.POLLUTED_SUFFIX
                else -> V8NovelStateOutputType.UNCERTAIN
            },
            action = when (state) {
                V8ChapterMarkState.NORMAL -> V8CleanAction.KEEP
                V8ChapterMarkState.WRONG -> V8CleanAction.MARK_ONLY
                else -> V8CleanAction.KEEP
            },
            reasons = v8Reasons(result, extraReasons)
        )
    }

    private fun v8Reasons(result: V8PsbmtResult, extraReasons: List<String> = emptyList()): List<String> {
        return buildList {
            add("v8 status=${result.status} type=${result.type} offset=${result.offset}")
            add("v8 confidence=${"%.4f".format(result.confidence)} ms=${result.ms}")
            if (result.cacheHit) add("v8 detectorCacheHit=true")
            if (result.evidence["dualStrongWrong"] == true) add("v8 dualStrongWrong=true")
            extraReasons.forEach { tag -> add(tag) }
            result.evidence["wholeCastOwnScore"]?.let { value ->
                if (value is Number) add("v8 castOwn=${"%.2f".format(value.toDouble())}")
            }
            result.evidence["wholeCastForeignLeadName"]?.let { value ->
                if (value is String && value.isNotBlank()) add("v8 foreignLead=$value")
            }
            result.evidence["suffixRepeatRatio"]?.let { value -> add("v8 suffixRepeatRatio=$value") }
            result.evidence["localRupture"]?.let { value -> add("v8 localRupture=$value") }
            result.evidence["futureRescue"]?.let { value -> add("v8 futureRescue=$value") }
            result.evidence["fragmentTail"]?.let { value -> add("v8 fragmentTail=$value") }
        }.distinct().take(12)
    }

    private companion object {
        private const val MIN_DUPLICATE_COMPACT_CHARS = 600
        private const val DUPLICATE_SUFFIX_COMPACT_CHARS = 480
        private const val MAX_DUPLICATE_SELF_REPEAT_RATIO = 0.35
        private const val TAIL_CLUSTER_MAX_GAP = 16
        private const val DUAL_CAST_MIN_SCORE = 2.2
        private const val DUAL_BIGRAM_MARGIN = 0.06
        private const val DUAL_SALIENT_RAW_MARGIN = 0.04
        private const val DUAL_SALIENT_RATIO_MARGIN = 0.18
        private const val DUAL_WORLD_FOREIGN_MIN = 3.0
        private const val DUAL_WORLD_OWN_MIN = 2.5
        private const val DUAL_SEMANTIC_MARGIN = 0.012
        private val OFFSET_REGEX = Regex("""\boffset=(\d+)\b""")
    }
}

data class V8SourceRunRequest(
    val title: String,
    val author: String,
    val sourceKey: String,
    val chapters: List<V8ChapterInput>,
    val markableChapterIndexes: Set<Int>? = null,
    val contextChapterIndexes: Set<Int> = emptySet(),
    val diagnosticSink: V8DiagnosticSink = V8DiagnosticSink.None
)

data class V8SourceRunResult(
    val title: String,
    val author: String,
    val sourceKey: String,
    val marks: List<V8ChapterMarkResult>,
    val planningMarks: List<V8ChapterMarkResult>
) {
    val latestObservedOrdinal: Int
        get() = marks.maxOfOrNull { mark -> mark.chapterIndex + 1 } ?: 0

    val latestNormalOrdinal: Int
        get() = marks
            .filter { mark -> mark.state == V8ChapterMarkState.NORMAL }
            .maxOfOrNull { mark -> mark.chapterIndex + 1 }
            ?: 0

    val firstBadTailOrdinal: Int?
        get() = V8TailBoundarySelector.firstBadTailOrdinal(marks)
}
