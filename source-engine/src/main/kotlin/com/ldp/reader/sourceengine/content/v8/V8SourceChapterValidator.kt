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
    private val referenceProfileCache = object : LinkedHashMap<String, CachedReferenceProfiles>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedReferenceProfiles>?): Boolean {
            return size > REFERENCE_PROFILE_CACHE_MAX_ENTRIES
        }
    }
    private val qualityCache = object : LinkedHashMap<String, V8ChapterQualityResult>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V8ChapterQualityResult>?): Boolean {
            return size > QUALITY_CACHE_MAX_ENTRIES
        }
    }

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
        val qualityByIndex = sorted.associate { chapter -> chapter.index to inspectQualityCached(chapter) }
        val qualityMs = System.currentTimeMillis() - qualityStartedAtMs
        val markableIndexes = request.markableChapterIndexes ?: sorted.map { chapter -> chapter.index }.toSet()
        val rawReferences = sorted.filter { chapter ->
            chapter.index in request.contextChapterIndexes &&
                qualityByIndex.getValue(chapter.index).usableForStory
        }
        val refProfiles = getOrBuildReferenceProfiles(request.title, rawReferences)
        val referenceChapters = refProfiles.referenceChapters
        val baselineLength = refProfiles.baselineLength
        val cleanedRefTexts = refProfiles.cleanedRefTexts
        val baseCast = refProfiles.baseCast
        val baseBigram = refProfiles.baseBigram
        val baseSalient = refProfiles.baseSalient
        val baseWorld = refProfiles.baseWorld
        val baseNarration = refProfiles.baseNarration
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
        val needsFutureContextIndexes = HashSet<Int>()
        val precomputedResultsByIndex = HashMap<Int, V8PsbmtResult>()
        val preparedStatesByIndex = HashMap<Int, PreparedChapterEval>()
        val fastPathSkipCounts = LinkedHashMap<String, Int>()
        var fastPathCount = 0
        var detectorMs = 0L
        var detectorCacheHits = 0

        fun buildDetectorInput(chapter: V8ChapterInput): V8PsbmtInput {
            val chosenReferences = selectEvenlySpacedReferences(
                referencesForChapter(chapter, referenceChapters),
                config.maxReferenceChapters
            )
            val next = sorted
                .asSequence()
                .filter { candidate -> candidate.index > chapter.index }
                .take(config.maxFutureChapters)
                .toList()
            return V8PsbmtInput(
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
                allReferenceTexts = cleanedRefTexts,
                peerMedianLength = baselineLength
            )
        }

        if (semanticModel is V8BgeSemanticModel) {
            val prefetchStartedAtMs = System.currentTimeMillis()
            val prefetchWindows = LinkedHashSet<String>()
            val cleanedRefSliceCache = HashMap<Int, String>()
            val cleanedFutureCache = HashMap<Int, String>()
            sorted.forEach { chapter ->
                if (chapter.index !in markableIndexes) return@forEach
                if (!qualityByIndex.getValue(chapter.index).usableForStory) return@forEach
                if (duplicateMatchesByIndex.containsKey(chapter.index)) return@forEach
                val detectorInput = buildDetectorInput(chapter)
                val prepared = detector.prepareOrFastPath(detectorInput)
                when (val outcome = prepared.outcome) {
                    is V8PreBgeOutcome.Cached -> {
                        precomputedResultsByIndex[chapter.index] = outcome.result
                        return@forEach
                    }
                    is V8PreBgeOutcome.FastPath -> {
                        precomputedResultsByIndex[chapter.index] = outcome.result
                        return@forEach
                    }
                    is V8PreBgeOutcome.Terminal -> {
                        precomputedResultsByIndex[chapter.index] = outcome.result
                        return@forEach
                    }
                    is V8PreBgeOutcome.Ready -> {
                        prepared.fastPathSkipReason?.let { skipReason ->
                            fastPathSkipCounts[skipReason] = (fastPathSkipCounts[skipReason] ?: 0) + 1
                        }
                        preparedStatesByIndex[chapter.index] = PreparedChapterEval(
                            input = detectorInput,
                            state = outcome.state,
                            cacheKey = prepared.cacheKey
                        )
                    }
                }
                val state = preparedStatesByIndex.getValue(chapter.index).state
                val chosenReferences = selectEvenlySpacedReferences(
                    referencesForChapter(chapter, referenceChapters),
                    config.maxReferenceChapters
                )
                chosenReferences.forEach { refChapter ->
                    val cleanedRef = cleanedRefSliceCache.getOrPut(refChapter.index) {
                        detector.cleanBody(refChapter.content, refChapter.title)
                            .take(config.maxReferenceCharsPerChapter)
                    }
                    if (cleanedRef.length >= config.minReferenceChapterChars) {
                        prefetchWindows.addAll(
                            v8SlidingWindows(
                                cleanedRef.take(5_000),
                                config.windowSize,
                                config.windowStride,
                                config.minWindowChars
                            )
                        )
                    }
                }
                val cleanBody = state.current.body
                if (cleanBody.length >= config.minCurrentChars) {
                    prefetchWindows.addAll(detector.semanticWindowTexts(cleanBody))
                }
                if (state.midSpliceCandidate != null) {
                    val nextChapters = sorted
                        .asSequence()
                        .filter { candidate -> candidate.index > chapter.index }
                        .take(config.maxFutureChapters)
                    var futureChars = 0
                    for (future in nextChapters) {
                        val cleanFuture = cleanedFutureCache.getOrPut(future.index) {
                            detector.cleanBody(future.content, future.title)
                        }
                        if (cleanFuture.length >= config.minFutureChapterChars) {
                            val remaining = (config.maxFutureCharsForTrust - futureChars).coerceAtLeast(0)
                            if (remaining > 0) {
                                val clipped = cleanFuture.take(remaining)
                                futureChars += clipped.length
                                prefetchWindows.addAll(
                                    v8SlidingWindows(
                                        clipped,
                                        config.windowSize,
                                        config.windowStride,
                                        config.minWindowChars
                                    )
                                )
                            }
                        }
                    }
                }
            }
            if (prefetchWindows.isNotEmpty()) {
                semanticModel.prefetch(prefetchWindows)
            }
            detectorMs += System.currentTimeMillis() - prefetchStartedAtMs
        }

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
                    val detectorStartedAtMs = System.currentTimeMillis()
                    val precomputed = precomputedResultsByIndex[chapter.index]
                    val prepared = preparedStatesByIndex[chapter.index]
                    val result = when {
                        precomputed != null -> precomputed
                        prepared != null -> detector.detectPrepared(prepared.input, prepared.state, prepared.cacheKey)
                        else -> detector.detect(buildDetectorInput(chapter))
                    }
                    detectorMs += System.currentTimeMillis() - detectorStartedAtMs
                    if (result.cacheHit) detectorCacheHits += 1
                    if (result.needsFutureContext) needsFutureContextIndexes += chapter.index
                    val isFastPathClean = result.evidence["fastPathClean"] == true
                    if (isFastPathClean) fastPathCount += 1
                    val castTags = if (isFastPathClean) {
                        listOf(V8TailBoundarySelector.OWN_CAST_CLEAN_REASON)
                    } else {
                        castMarkTags(baseCast, chapter.content)
                    }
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
                baselineLength = baselineLength,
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

            applyAdjacentEntityContinuityRescue(
                marks = marks,
                sortedByIndex = sortedByIndex,
                qualityByIndex = qualityByIndex,
                baselineLength = baselineLength
            )

            applyDualClusterTailRefinement(
            marks = marks,
            sortedByIndex = sortedByIndex,
            qualityByIndex = qualityByIndex,
            referenceChapters = referenceChapters,
            cleanedRefTexts = cleanedRefTexts,
            baselineLength = baselineLength,
            activeCast = activeCast,
            baseCast = baseCast,
            baseBigram = baseBigram,
            baseSalient = baseSalient,
            baseWorld = baseWorld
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
            planningMarks = marks,
            needsFutureContextIndexes = needsFutureContextIndexes
        )
        val totalMs = System.currentTimeMillis() - startedAtMs
        val fpSkipSummary = fastPathSkipCounts.entries
            .sortedByDescending { it.value }
            .take(5)
            .joinToString(",") { (skipReason, skipCount) -> "$skipReason:$skipCount" }
            .ifEmpty { "none" }
        request.diagnosticSink.record(
            v8DiagnosticLine(
                "v8.perf",
                "source" to request.sourceKey,
                "qualityMs" to qualityMs,
                "detectorMs" to detectorMs,
                "fastPath" to fastPathCount,
                "fpSkip" to fpSkipSummary,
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

    private fun inspectQualityCached(chapter: V8ChapterInput): V8ChapterQualityResult {
        val key = qualityCacheKey(chapter)
        synchronized(qualityCache) {
            qualityCache[key]?.let { cached -> return cached }
        }
        val inspected = qualityGate.inspect(chapter)
        synchronized(qualityCache) {
            qualityCache[key] = inspected
        }
        return inspected
    }

    private fun qualityCacheKey(chapter: V8ChapterInput): String {
        val digest = MessageDigest.getInstance("MD5")
        fun update(value: String) {
            digest.update(value.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        update(chapter.index.toString())
        update(chapter.title)
        chapter.contentQualitySignal?.let { signal ->
            update(signal.qualityScore.toString())
            update(signal.coherenceScore.toString())
            update(signal.cleanedLength.toString())
            update(signal.warnings.joinToString("\u0001"))
        } ?: update("")
        update(chapter.content.length.toString())
        update(chapter.content)
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun getOrBuildReferenceProfiles(
        title: String,
        rawReferences: List<V8ChapterInput>
    ): CachedReferenceProfiles {
        val cacheKey = referenceProfilesCacheKey(title, rawReferences)
        synchronized(referenceProfileCache) {
            referenceProfileCache[cacheKey]?.let { cached -> return cached }
        }
        val consistentReferences = if (rawReferences.size >= 4) {
            V8BookCastProfile.filterConsistentReferences(
                chapters = rawReferences,
                minKeep = maxOf(config.minReferenceChapters, rawReferences.size - 2),
                bookTitle = title
            )
        } else {
            rawReferences
        }
        val cleanedConsistentTexts = consistentReferences.map { chapter ->
            detector.cleanBody(chapter.content, chapter.title)
        }
        val referenceChapters: List<V8ChapterInput>
        val cleanedRefFullTexts: List<String>
        if (consistentReferences.size > config.minReferenceChapters) {
            val cleanedSlices = cleanedConsistentTexts.map { it.take(2_500) }
            val dedupedSlices = V8SalientNgramProfile.deduplicateNearDuplicateTexts(
                texts = cleanedSlices,
                minKeep = config.minReferenceChapters,
                similarityThreshold = 0.90,
                maxChars = 2_500
            )
            if (dedupedSlices.size == cleanedSlices.size) {
                referenceChapters = consistentReferences
                cleanedRefFullTexts = cleanedConsistentTexts
            } else {
                var ptr = 0
                val keptIndices = ArrayList<Int>(dedupedSlices.size)
                for (index in cleanedSlices.indices) {
                    if (ptr < dedupedSlices.size && cleanedSlices[index] == dedupedSlices[ptr]) {
                        ptr += 1
                        keptIndices.add(index)
                    }
                }
                referenceChapters = keptIndices.map { consistentReferences[it] }
                cleanedRefFullTexts = keptIndices.map { cleanedConsistentTexts[it] }
            }
        } else {
            referenceChapters = consistentReferences
            cleanedRefFullTexts = cleanedConsistentTexts
        }
        val usableRefLengths = cleanedRefFullTexts
            .map { it.length }
            .filter { it >= config.minReferenceChapterChars }
            .sorted()
        val baselineLength = if (usableRefLengths.size >= 4) usableRefLengths[usableRefLengths.size / 2] else null
        val cleanedRefTexts = cleanedRefFullTexts
            .map { it.take(config.maxReferenceCharsPerChapter) }
            .filter { text -> text.length >= config.minReferenceChapterChars }
            .ifEmpty { referenceChapters.map { it.content } }
        val baseCast = if (referenceChapters.size >= 2) {
            V8BookCastProfile.build(
                referenceTexts = referenceChapters.map { chapter -> chapter.content },
                bookTitle = title,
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
        val built = CachedReferenceProfiles(
            referenceChapters = referenceChapters,
            baselineLength = baselineLength,
            cleanedRefTexts = cleanedRefTexts,
            baseCast = baseCast,
            baseBigram = baseBigram,
            baseSalient = baseSalient,
            baseWorld = baseWorld,
            baseNarration = baseNarration
        )
        synchronized(referenceProfileCache) {
            referenceProfileCache[cacheKey] = built
        }
        return built
    }

    private fun referenceProfilesCacheKey(
        title: String,
        rawReferences: List<V8ChapterInput>
    ): String {
        val digest = MessageDigest.getInstance("MD5")
        fun update(value: String) {
            digest.update(value.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        update(title)
        update(config.minReferenceChapters.toString())
        update(config.minReferenceChapterChars.toString())
        update(config.maxReferenceCharsPerChapter.toString())
        update(rawReferences.size.toString())
        rawReferences.forEach { chapter ->
            update(chapter.index.toString())
            update(chapter.title)
            update(chapter.content.length.toString())
            update(chapter.content)
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private data class CachedReferenceProfiles(
        val referenceChapters: List<V8ChapterInput>,
        val baselineLength: Int?,
        val cleanedRefTexts: List<String>,
        val baseCast: V8BookCastProfile?,
        val baseBigram: V8BigramProfile?,
        val baseSalient: V8SalientNgramProfile?,
        val baseWorld: V8WorldFingerprint?,
        val baseNarration: V8NarrationStyle?
    )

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

    /**
     * Detects exact, suffix, or middle-slice duplicate chapters among [chapters].
     * Returns a map of `duplicateChapterIndex -> earliestMatchingChapterIndex`.
     */
    fun findExactDuplicateMatches(
        chapters: List<V8ChapterInput>,
        targetChapterIndexes: Set<Int>? = null
    ): Map<Int, Int> {
        if (chapters.size < 2) return emptyMap()
        val sorted = chapters.sortedBy { chapter -> chapter.index }
        val qualityByIndex = sorted.associate { chapter -> chapter.index to inspectQualityCached(chapter) }
        val markableIndexes = targetChapterIndexes ?: sorted.map { chapter -> chapter.index }.toSet()
        return detectExactDuplicates(sorted, qualityByIndex, markableIndexes)
            .mapValues { (_, match) -> match.earlierChapterIndex }
    }

    private fun detectExactDuplicates(
        sorted: List<V8ChapterInput>,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        markableIndexes: Set<Int>
    ): Map<Int, DuplicateMatch> {
        val firstIndexByDigest = HashMap<String, Int>(sorted.size)
        val firstIndexBySuffixDigest = HashMap<String, Int>(sorted.size)
        val compactByIndex = HashMap<Int, String>(sorted.size)
        val midSliceByIndex = HashMap<Int, String>(sorted.size)
        val indexByWinnowHash = HashMap<Long, MutableList<Int>>(sorted.size * 16)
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
            if (compact.length >= MIN_MIDDLE_DUPLICATE_COMPACT_CHARS) {
                val midStart = (compact.length - DUPLICATE_MIDDLE_COMPACT_CHARS) / 2
                val midSlice = compact.substring(midStart, midStart + DUPLICATE_MIDDLE_COMPACT_CHARS)
                val hashes = winnowedHashes(compact)
                if (chapter.index in markableIndexes && chapter.index !in duplicates) {
                    val matchedEarlier = findEarlierMiddleMatch(
                        chapterIndex = chapter.index,
                        compact = compact,
                        midSlice = midSlice,
                        hashes = hashes,
                        compactByIndex = compactByIndex,
                        midSliceByIndex = midSliceByIndex,
                        indexByWinnowHash = indexByWinnowHash
                    )
                    if (matchedEarlier != null) {
                        duplicates[chapter.index] = DuplicateMatch(matchedEarlier, suffixOnly = true)
                    }
                }
                compactByIndex[chapter.index] = compact
                midSliceByIndex[chapter.index] = midSlice
                for (hash in hashes) {
                    val bucket = indexByWinnowHash.getOrPut(hash) { ArrayList(2) }
                    if (bucket.size < MAX_WINNOW_CANDIDATES_PER_HASH && bucket.lastOrNull() != chapter.index) {
                        bucket.add(chapter.index)
                    }
                }
            }
        }
        return duplicates
    }

    private fun findEarlierMiddleMatch(
        chapterIndex: Int,
        compact: String,
        midSlice: String,
        hashes: LongArray,
        compactByIndex: Map<Int, String>,
        midSliceByIndex: Map<Int, String>,
        indexByWinnowHash: Map<Long, List<Int>>
    ): Int? {
        val checkedCandidates = HashSet<Int>()
        var matchedEarlier: Int? = null
        for (hash in hashes) {
            val candidates = indexByWinnowHash[hash] ?: continue
            for (earlierIdx in candidates) {
                if (earlierIdx >= chapterIndex || !checkedCandidates.add(earlierIdx)) continue
                val earlierCompact = compactByIndex[earlierIdx] ?: continue
                val earlierMid = midSliceByIndex[earlierIdx]
                if (earlierCompact.contains(midSlice) ||
                    (earlierMid != null && compact.contains(earlierMid))
                ) {
                    if (matchedEarlier == null || earlierIdx < matchedEarlier) {
                        matchedEarlier = earlierIdx
                    }
                }
            }
        }
        return matchedEarlier
    }

    private fun winnowedHashes(compact: String): LongArray {
        val k = DUPLICATE_WINNOW_K
        val w = DUPLICATE_WINNOW_W
        val n = compact.length
        if (n < k) return LongArray(0)
        val m = n - k + 1
        var powK = 1L
        repeat(k - 1) { powK *= ROLLING_BASE }

        val hashes = LongArray(m)
        var h = 0L
        for (j in 0 until k) {
            h = h * ROLLING_BASE + compact[j].code.toLong()
        }
        hashes[0] = h
        for (pos in 1 until m) {
            h = (h - compact[pos - 1].code.toLong() * powK) * ROLLING_BASE + compact[pos + k - 1].code.toLong()
            hashes[pos] = h
        }

        if (m <= w) {
            var minHash = hashes[0]
            for (i in 1 until m) {
                if (hashes[i] < minHash) minHash = hashes[i]
            }
            return longArrayOf(minHash)
        }

        val selected = ArrayList<Long>((m / (w / 2)) + 4)
        val deque = IntArray(m)
        var head = 0
        var tail = 0
        var lastChosenIdx = -1
        for (i in 0 until m) {
            while (tail > head && hashes[deque[tail - 1]] >= hashes[i]) {
                tail -= 1
            }
            deque[tail++] = i
            while (head < tail && deque[head] <= i - w) {
                head += 1
            }
            if (i >= w - 1) {
                val minIdx = deque[head]
                if (minIdx != lastChosenIdx) {
                    selected.add(hashes[minIdx])
                    lastChosenIdx = minIdx
                }
            }
        }
        return selected.toLongArray()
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
        baselineLength: Int?,
        baseCast: V8BookCastProfile,
        baseBigram: V8BigramProfile?,
        baseSalient: V8SalientNgramProfile?,
        baseWorld: V8WorldFingerprint?,
        baseNarration: V8NarrationStyle?,
        detectorMsAccumulator: (Long) -> Unit,
        cacheHitAccumulator: () -> Unit
    ): V8BookCastProfile? {
        if (marks.none { it.state == V8ChapterMarkState.WRONG || it.state == V8ChapterMarkState.INCONCLUSIVE }) {
            return null
        }
        fun rerunRescue(
            bridged: V8BookCastProfile.BridgedCastResult,
            previousMemberNames: Set<String>
        ): Boolean {
            val addedNames = bridged.profile.members
                .asSequence()
                .map { it.name }
                .filterTo(HashSet()) { it !in previousMemberNames }
            if (addedNames.isEmpty()) return false
            var changed = false
            for (i in marks.indices) {
                val mark = marks[i]
                if (mark.state != V8ChapterMarkState.WRONG && mark.state != V8ChapterMarkState.INCONCLUSIVE) continue
                if (mark.state == V8ChapterMarkState.INCONCLUSIVE) {
                    val hasOwnCastZero = mark.reasons.any { it.trim() == V8TailBoundarySelector.OWN_CAST_ZERO_REASON }
                    val hasOwnCastClean = mark.reasons.any { it.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON }
                    val foreignLead = mark.reasons.firstNotNullOfOrNull { line ->
                        line.substringAfter("v8 foreignLead=", "").takeIf { it.isNotEmpty() }
                    }
                    if (!hasOwnCastZero && !foreignLead.isNullOrBlank() && foreignLead !in addedNames) continue
                    if (hasOwnCastClean && (foreignLead.isNullOrBlank() || foreignLead !in addedNames)) continue
                }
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
                        allReferenceTexts = cleanedRefTexts,
                        peerMedianLength = baselineLength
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

        val baseNames = baseCast.members.mapTo(HashSet(baseCast.members.size * 2)) { it.name }
        val hop1Changed = rerunRescue(hop1, baseNames)
        var latestProfile = hop1.profile
        if (marks.none { it.state == V8ChapterMarkState.WRONG || it.state == V8ChapterMarkState.INCONCLUSIVE }) {
            return latestProfile
        }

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
            val hop1Names = hop1.profile.members.mapTo(HashSet(hop1.profile.members.size * 2)) { it.name }
            hop2Changed = rerunRescue(hop2, hop1Names)
            if (hop2Changed) latestProfile = hop2.profile
        }
        return if (hop1Changed || hop2Changed) latestProfile else null
    }

    private fun applyAdjacentEntityContinuityRescue(
        marks: MutableList<V8ChapterMarkResult>,
        sortedByIndex: Map<Int, V8ChapterInput>,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        baselineLength: Int?
    ) {
        if (marks.isEmpty()) return
        val cleanedBodyCache = HashMap<Int, String>(marks.size * 2)
        val entitiesCache = HashMap<String, Set<String>>(marks.size * 4)

        fun cleanedBody(chapterIndex: Int): String? {
            return cleanedBodyCache[chapterIndex] ?: run {
                val chapter = sortedByIndex[chapterIndex] ?: return@run null
                detector.cleanBody(chapter.content, chapter.title).also { body ->
                    cleanedBodyCache[chapterIndex] = body
                }
            }
        }

        fun entitiesFor(chapterIndex: Int, tag: String, slice: String): Set<String> {
            return entitiesCache.getOrPut("$chapterIndex#$tag") {
                V8BookCastProfile.extractStrongEntityNames(slice, minRawHits = 1)
            }
        }

        fun recurringEntitiesFor(chapterIndex: Int, fullText: String): Set<String> {
            return entitiesCache.getOrPut("$chapterIndex#R") {
                V8BookCastProfile.extractRecurringFramedEntities(fullText, minFrameHits = 2)
            }
        }

        fun sliceEntitiesUnion(
            chapterIndex: Int,
            tag: String,
            slice: String,
            fullText: String,
            strongNames: Set<String>
        ): Set<String> {
            val recurringInSlice = recurringEntitiesFor(chapterIndex, fullText).filter { name ->
                name in strongNames || V8BookCastProfile.countOccurrences(slice, name) >= 1
            }
            if (recurringInSlice.isEmpty()) return strongNames
            return LinkedHashSet<String>(strongNames.size + recurringInSlice.size).apply {
                addAll(strongNames)
                addAll(recurringInSlice)
            }
        }

        for (pass in 1..5) {
            val snapshot = marks.toList()
            var changedInPass = false
            for (i in snapshot.indices) {
                val mark = snapshot[i]
                val isSuspectInconclusive = mark.state == V8ChapterMarkState.INCONCLUSIVE &&
                    mark.reasons.any { it.contains("status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED}") }
                if (mark.state != V8ChapterMarkState.WRONG && !isSuspectInconclusive) continue
                val hasFragmentTail = mark.reasons.any { it.contains("fragmentTail=true") }
                val hasDualStrongWrong = mark.reasons.any { it.contains("dualStrongWrong=true") }
                if (mark.reasons.any {
                        it.contains("fragmentSoup") ||
                            it.contains("extrapolated") ||
                            it.contains("embeddedHeading") ||
                            it.contains("duplicate")
                    }
                ) {
                    continue
                }
                val quality = qualityByIndex[mark.chapterIndex] ?: continue
                if (!quality.usableForStory) continue

                val curText = cleanedBody(mark.chapterIndex) ?: continue
                if (curText.length < ENTITY_CONTINUITY_MIN_BODY_CHARS) continue
                if (baselineLength != null && baselineLength >= 1800 && curText.length < (baselineLength * 55) / 100) {
                    continue
                }

                val header = mark.reasons.firstOrNull().orEmpty()
                val typeName = V8_TYPE_REGEX.find(header)?.groupValues?.getOrNull(1)
                val offset = OFFSET_REGEX.find(header)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (hasFragmentTail && (typeName != V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT.name || hasDualStrongWrong)) {
                    continue
                }

                val prevIdx = findAdjacentNormalMarkIndex(snapshot, i, step = -1)
                val nextIdx = findAdjacentNormalMarkIndex(snapshot, i, step = 1)
                if (prevIdx == null && nextIdx == null) continue

                val prevMark = prevIdx?.let { snapshot[it] }
                val nextMark = nextIdx?.let { snapshot[it] }
                val prevFull = prevMark?.let { pm -> cleanedBody(pm.chapterIndex) }
                val nextFull = nextMark?.let { nm -> cleanedBody(nm.chapterIndex) }
                val prevTail = prevFull?.takeLast(ENTITY_CONTINUITY_SLICE_CHARS)
                val nextHead = nextFull?.take(ENTITY_CONTINUITY_SLICE_CHARS)

                val rescued = when (typeName) {
                    V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT.name,
                    V8PsbmtType.POSSIBLE_TAIL_CLUSTER.name -> {
                        val curHead = curText.take(ENTITY_CONTINUITY_SLICE_CHARS)
                        val curTail = curText.takeLast(ENTITY_CONTINUITY_SLICE_CHARS)
                        val curHeadStrong = entitiesFor(mark.chapterIndex, "H", curHead)
                        val curTailStrong = entitiesFor(mark.chapterIndex, "T", curTail)
                        val curHeadNames = sliceEntitiesUnion(mark.chapterIndex, "H", curHead, curText, curHeadStrong)
                        val curTailNames = sliceEntitiesUnion(mark.chapterIndex, "T", curTail, curText, curTailStrong)

                        val prevStrong = prevTail?.let { pt -> entitiesFor(prevMark.chapterIndex, "T", pt) }.orEmpty()
                        val nextStrong = nextHead?.let { nh -> entitiesFor(nextMark.chapterIndex, "H", nh) }.orEmpty()
                        val prevNames = if (prevTail != null) {
                            sliceEntitiesUnion(prevMark.chapterIndex, "T", prevTail, prevFull, prevStrong)
                        } else {
                            emptySet()
                        }
                        val nextNames = if (nextHead != null) {
                            sliceEntitiesUnion(nextMark.chapterIndex, "H", nextHead, nextFull, nextStrong)
                        } else {
                            emptySet()
                        }

                        val (prevBridge, prevQualified) = if (prevTail != null) {
                            bridgedEntityMatch(prevTail, prevStrong, prevNames, curHead, curHeadStrong, curHeadNames)
                        } else {
                            0 to false
                        }
                        val prevTailContinues = prevTail != null &&
                            bridgedEntityMatch(prevTail, prevStrong, prevNames, curTail, curTailStrong, curTailNames).first >= 1
                        val (nextBridge, nextQualified) = if (nextHead != null) {
                            bridgedEntityMatch(curTail, curTailStrong, curTailNames, nextHead, nextStrong, nextNames)
                        } else {
                            0 to false
                        }

                        val directRescued = (prevBridge >= 2 && prevQualified && prevTailContinues) ||
                            (nextBridge >= 2 && nextQualified) ||
                            (prevBridge >= 1 && nextBridge >= 1 && (prevQualified || nextQualified))
                        if (directRescued) {
                            true
                        } else if (!hasFragmentTail && !V8FragmentCoherenceAnalyzer.quickSoupRisk(mark.chapterTitle, curText).confirmed) {
                            val prevCutIdx = prevIdx?.let { findCutawayNormalMarkIndex(snapshot, i, -1, it) }
                            val nextCutIdx = nextIdx?.let { findCutawayNormalMarkIndex(snapshot, i, 1, it) }
                            val curFullStrong = entitiesFor(mark.chapterIndex, "F", curText)
                            val cutTailWindow = minOf(
                                ENTITY_CONTINUITY_SLICE_CHARS,
                                maxOf(600, (curText.length * 42) / 100)
                            )
                            val curCutTail = curText.takeLast(cutTailWindow)
                            listOfNotNull(prevCutIdx, nextCutIdx).any { cutIdx ->
                                val cutMark = snapshot[cutIdx]
                                val cutFull = cleanedBody(cutMark.chapterIndex)
                                if (cutFull == null) {
                                    false
                                } else {
                                    val cutFullStrong = entitiesFor(cutMark.chapterIndex, "F", cutFull)
                                    val union = LinkedHashSet<String>(curFullStrong.size + cutFullStrong.size).apply {
                                        addAll(curFullStrong)
                                        addAll(cutFullStrong)
                                    }
                                    var sharedCount = 0
                                    var tailSharedCount = 0
                                    var hasStrongDual = false
                                    for (name in union) {
                                        if (name.length < 2) continue
                                        val curHits = V8BookCastProfile.countOccurrences(curText, name)
                                        val cutHits = V8BookCastProfile.countOccurrences(cutFull, name)
                                        if (curHits >= 2 && cutHits >= 1) {
                                            sharedCount += 1
                                            if (V8BookCastProfile.countOccurrences(curCutTail, name) >= 1) {
                                                tailSharedCount += 1
                                            }
                                            if (cutHits >= 2) hasStrongDual = true
                                        }
                                    }
                                    val minTailShared = if (cutIdx < i) 2 else 1
                                    sharedCount >= 2 && hasStrongDual && tailSharedCount >= minTailShared
                                }
                            }
                        } else {
                            false
                        }
                    }

                    V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT.name -> {
                        if (offset != null && offset in 1 until curText.length) {
                            val suffixText = curText.substring(offset)
                            val suffixNames = entitiesFor(mark.chapterIndex, "S$offset", suffixText)
                            val nextBridge = if (nextHead != null) {
                                val nextNames = entitiesFor(nextMark.chapterIndex, "H", nextHead)
                                sharedStrongEntityCount(suffixText, suffixNames, nextHead, nextNames)
                            } else {
                                0
                            }
                            val prevBridge = if (prevTail != null) {
                                val prevNames = entitiesFor(prevMark.chapterIndex, "T", prevTail)
                                sharedStrongEntityCount(prevTail, prevNames, suffixText, suffixNames)
                            } else {
                                0
                            }
                            if (nextBridge >= 3 || prevBridge >= 3) {
                                true
                            } else if (hasFragmentTail) {
                                false
                            } else if (nextBridge >= 2 || prevBridge >= 2) {
                                true
                            } else {
                                val repeatOk = suffixText.length >= 250 &&
                                    v8RepeatedNgramRatio(suffixText) >= config.fragmentRepeatRatio
                                if (!repeatOk) {
                                    false
                                } else {
                                    val foreignLead = mark.reasons.firstNotNullOfOrNull { line ->
                                        line.substringAfter("v8 foreignLead=", "").takeIf { it.isNotEmpty() }
                                    }
                                    val prefixText = curText.substring(0, offset)
                                    val rescuedByPrevLead = if (
                                        prevMark != null &&
                                        prevFull != null &&
                                        prevMark.reasons.any { it.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON }
                                    ) {
                                        val prevTitle = prevMark.chapterTitle
                                        val candidateEntities = LinkedHashSet<String>().apply {
                                            addAll(suffixNames)
                                            addAll(entitiesFor(mark.chapterIndex, "F", curText))
                                            addAll(entitiesFor(prevMark.chapterIndex, "F", prevFull))
                                        }
                                        val foreignLeadMatchedInPrev = foreignLead.isNullOrBlank() ||
                                            V8BookCastProfile.countOccurrences(prevFull, foreignLead) >= 2 ||
                                            prevTitle.contains(foreignLead)
                                        candidateEntities.any { entity ->
                                            entity.length >= 2 &&
                                                V8BookCastProfile.countOccurrences(prefixText, entity) >= 2 &&
                                                V8BookCastProfile.countOccurrences(suffixText, entity) >= 2 &&
                                                (V8BookCastProfile.countOccurrences(prevFull, entity) >= 2 ||
                                                    prevTitle.contains(entity)) &&
                                                (foreignLeadMatchedInPrev || foreignLead == entity)
                                        }
                                    } else {
                                        false
                                    }
                                    rescuedByPrevLead || (
                                        nextMark != null &&
                                            nextFull != null &&
                                            !foreignLead.isNullOrBlank() &&
                                            foreignLead.length >= 2 &&
                                            nextMark.reasons.any { it.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON } &&
                                            V8BookCastProfile.countOccurrences(suffixText, foreignLead) >= 3 &&
                                            V8BookCastProfile.countOccurrences(nextFull, foreignLead) >= 3 &&
                                            (
                                                V8BookCastProfile.countOccurrences(prefixText, foreignLead) >= 1 ||
                                                    sharedStrongEntityCount(
                                                        suffixText,
                                                        suffixNames,
                                                        nextFull,
                                                        entitiesFor(nextMark.chapterIndex, "F", nextFull)
                                                    ) >= 2
                                                )
                                        )
                                }
                            }
                        } else {
                            false
                        }
                    }

                    else -> false
                }

                if (rescued) {
                    marks[i] = mark.copy(
                        state = V8ChapterMarkState.NORMAL,
                        confidence = 0.78,
                        suggestionState = V8NovelStateOutputType.NORMAL,
                        action = V8CleanAction.KEEP,
                        reasons = (mark.reasons + "v8 adjacentEntityContinuity=true").take(12)
                    )
                    changedInPass = true
                }
            }
            if (!changedInPass) break
        }
    }

    private fun findAdjacentNormalMarkIndex(
        marks: List<V8ChapterMarkResult>,
        originPos: Int,
        step: Int
    ): Int? {
        val originChapterIndex = marks[originPos].chapterIndex
        var cursor = originPos + step
        var skippedNonStory = 0
        while (cursor in marks.indices) {
            val candidate = marks[cursor]
            val gap = kotlin.math.abs(candidate.chapterIndex - originChapterIndex)
            val maxGap = if (skippedNonStory > 0) 3 else 2
            if (gap > maxGap) return null
            if (candidate.state == V8ChapterMarkState.NON_STORY) {
                if (skippedNonStory >= 1) return null
                skippedNonStory += 1
                cursor += step
                continue
            }
            return if (candidate.state == V8ChapterMarkState.NORMAL) cursor else null
        }
        return null
    }

    private fun findCutawayNormalMarkIndex(
        marks: List<V8ChapterMarkResult>,
        originPos: Int,
        step: Int,
        firstNormalPos: Int
    ): Int? {
        val originChapterIndex = marks[originPos].chapterIndex
        var cursor = firstNormalPos + step
        var skippedNonStory = 0
        while (cursor in marks.indices) {
            val candidate = marks[cursor]
            val gap = kotlin.math.abs(candidate.chapterIndex - originChapterIndex)
            val maxGap = if (skippedNonStory > 0) 4 else 3
            if (gap > maxGap) return null
            if (candidate.state == V8ChapterMarkState.NON_STORY) {
                if (skippedNonStory >= 1) return null
                skippedNonStory += 1
                cursor += step
                continue
            }
            if (candidate.state != V8ChapterMarkState.NORMAL) return null
            val castOwn = extractCastOwn(candidate)
            val hasOwnCastClean = candidate.reasons.any { reason ->
                val trimmed = reason.trim()
                trimmed == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON ||
                    trimmed == "v8 fastPathClean=true" ||
                    trimmed == "v8 ownCastClean=true"
            }
            return if (hasOwnCastClean || (castOwn != null && castOwn >= 3.0)) cursor else null
        }
        return null
    }

    private fun extractCastOwn(mark: V8ChapterMarkResult): Double? {
        return mark.reasons.firstNotNullOfOrNull { reason ->
            CAST_OWN_REGEX.find(reason)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        }
    }

    private fun sharedStrongEntityCount(
        sourceText: String,
        sourceNames: Set<String>,
        targetText: String,
        targetNames: Set<String>
    ): Int {
        if (sourceNames.isEmpty() && targetNames.isEmpty()) return 0
        val union = LinkedHashSet<String>(sourceNames.size + targetNames.size)
        union.addAll(sourceNames)
        union.addAll(targetNames)
        return union.count { name ->
            (name in sourceNames && (name in targetNames || targetText.contains(name))) ||
                (name in targetNames && sourceText.contains(name))
        }
    }

    private fun bridgedEntityMatch(
        sourceText: String,
        sourceStrong: Set<String>,
        sourceAll: Set<String>,
        targetText: String,
        targetStrong: Set<String>,
        targetAll: Set<String>
    ): Pair<Int, Boolean> {
        if (sourceAll.isEmpty() && targetAll.isEmpty()) return 0 to false
        val union = LinkedHashSet<String>(sourceAll.size + targetAll.size)
        union.addAll(sourceAll)
        union.addAll(targetAll)
        var count = 0
        var hasQualified = false
        for (name in union) {
            val bridged = (name in sourceAll && (name in targetAll || targetText.contains(name))) ||
                (name in targetAll && sourceText.contains(name))
            if (!bridged) continue
            count += 1
            if (!hasQualified) {
                hasQualified = name in sourceStrong ||
                    name in targetStrong ||
                    (V8BookCastProfile.countOccurrences(sourceText, name) >= 2 &&
                        V8BookCastProfile.countOccurrences(targetText, name) >= 2)
            }
        }
        return count to hasQualified
    }

    private fun applyDualClusterTailRefinement(
        marks: MutableList<V8ChapterMarkResult>,
        sortedByIndex: Map<Int, V8ChapterInput>,
        qualityByIndex: Map<Int, V8ChapterQualityResult>,
        referenceChapters: List<V8ChapterInput>,
        cleanedRefTexts: List<String>,
        baselineLength: Int?,
        activeCast: V8BookCastProfile?,
        baseCast: V8BookCastProfile?,
        baseBigram: V8BigramProfile?,
        baseSalient: V8SalientNgramProfile?,
        baseWorld: V8WorldFingerprint?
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

        val sortedStoryMarks = marks
            .asSequence()
            .filter { mark -> mark.state != V8ChapterMarkState.NON_STORY }
            .sortedBy { mark -> mark.chapterIndex }
            .toList()
        val clusterMarks = ArrayList<V8ChapterMarkResult>()
        clusterMarks.add(badStoryMarks.last())
        for (idx in badStoryMarks.lastIndex - 1 downTo 0) {
            val prevMark = badStoryMarks[idx]
            val earliestSoFar = clusterMarks.last()
            val gap = earliestSoFar.chapterIndex - prevMark.chapterIndex
            val canLink = gap <= TAIL_CLUSTER_MAX_GAP ||
                (gap <= TAIL_CLUSTER_SPARSE_MAX_GAP &&
                    !hasAdjacentNormalPairInOpenRange(
                        sortedStoryMarks,
                        prevMark.chapterIndex,
                        earliestSoFar.chapterIndex
                    ))
            if (canLink) {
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
        val refBigram = baseBigram ?: V8BigramProfile.build(cleanedRefTexts)
        val badTailBigram = V8BigramProfile.build(clusterSuffixTexts)
        val refSalient = baseSalient ?: V8SalientNgramProfile.build(cleanedRefTexts)
        val badTailSalient = V8SalientNgramProfile.build(clusterSuffixTexts)
        val activeCastNames = activeCast?.members?.mapTo(HashSet(activeCast.members.size * 2)) { it.name }.orEmpty()
        val refWorld = if (baseWorld != null && activeCast === baseCast) {
            baseWorld
        } else {
            V8WorldFingerprint.build(cleanedRefTexts, activeCastNames)
        }
        val badTailWorld = V8WorldFingerprint.build(clusterSuffixTexts, activeCastNames)

        val bgeModel = semanticModel as? V8BgeSemanticModel
        val refVectors = if (bgeModel != null) {
            val refWindows = selectEvenlySpacedReferences(referenceChapters, config.maxReferenceChapters).flatMap { chapter ->
                v8SlidingWindows(chapter.content.take(5_000), config.windowSize, config.windowStride, config.minWindowChars)
            }
            bgeModel.embedAll(refWindows)
        } else {
            emptyList()
        }
        val badTailVectors = if (bgeModel != null) {
            val badWindows = clusterSuffixTexts.takeLast(4).flatMap { content ->
                v8SlidingWindows(content.take(2_800), config.windowSize, config.windowStride, config.minWindowChars)
            }
            bgeModel.embedAll(badWindows)
        } else {
            emptyList()
        }

        val lookbackStart = resolveTailClusterLookbackStart(sortedStoryMarks, earliestClusterIndex)
        for (i in marks.indices) {
            val mark = marks[i]
            if (mark.chapterIndex < lookbackStart) continue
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
                    val chapterVectors = bgeModel.embedAll(chapterWindows)
                    val refScore = v8Median(chapterVectors.map { vec -> v8TopCosineMeanSimple(vec, refVectors, 4) })
                    val badScore = v8Median(chapterVectors.map { vec -> v8TopCosineMeanSimple(vec, badTailVectors, 4) })
                    if (badScore - refScore >= DUAL_SEMANTIC_MARGIN) {
                        additions.add(V8TailBoundarySelector.DUAL_SEMANTIC_BAD_TAIL_REASON)
                    }
                }
            }
            val clusterHasSoup = clusterMarks.any { m ->
                m.reasons.any { it.trim() == V8TailBoundarySelector.FRAGMENT_SOUP_REASON }
            }
            val holeCleanedLen = detector.cleanBody(chapter.content, chapter.title).length
            val hasSoupSuspect = mark.reasons.any { it.contains("v8 fragmentSoupSuspect=true") }
            val sharpNonPaginatedCliff = baselineLength != null &&
                baselineLength >= CLIFF_BASELINE_MIN_CHARS &&
                !V8FragmentCoherenceAnalyzer.isPaginatedOrPartTitle(chapter.title) &&
                holeCleanedLen in 500..(baselineLength * 58 / 100)
            if (clusterHasSoup && (hasSoupSuspect || sharpNonPaginatedCliff)) {
                additions.add(V8TailBoundarySelector.DUAL_CLIFF_SOUP_BAD_TAIL_REASON)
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

    private fun hasAdjacentNormalPairInOpenRange(
        sortedStoryMarks: List<V8ChapterMarkResult>,
        leftExclusive: Int,
        rightExclusive: Int
    ): Boolean {
        var prevNormalIndex: Int? = null
        for (mark in sortedStoryMarks) {
            val idx = mark.chapterIndex
            if (idx <= leftExclusive) continue
            if (idx >= rightExclusive) break
            if (mark.state == V8ChapterMarkState.NORMAL) {
                val prev = prevNormalIndex
                if (prev != null && idx - prev <= 2) return true
                prevNormalIndex = idx
            } else {
                prevNormalIndex = null
            }
        }
        return false
    }

    private fun resolveTailClusterLookbackStart(
        sortedStoryMarks: List<V8ChapterMarkResult>,
        earliestClusterIndex: Int
    ): Int {
        val lookbackFloor = earliestClusterIndex - TAIL_CLUSTER_PRE_LOOKBACK
        val preceding = sortedStoryMarks.filter { mark ->
            mark.chapterIndex in (lookbackFloor - 2) until earliestClusterIndex
        }
        var nextNormalIndex: Int? = null
        for (idx in preceding.lastIndex downTo 0) {
            val mark = preceding[idx]
            if (mark.state == V8ChapterMarkState.NORMAL) {
                if (mark.reasons.any { reason -> reason.trim() == V8TailBoundarySelector.OWN_CAST_CLEAN_REASON }) {
                    return mark.chapterIndex + 1
                }
                val higherNormal = nextNormalIndex
                if (higherNormal != null && higherNormal - mark.chapterIndex <= 2) {
                    return higherNormal + 1
                }
                nextNormalIndex = mark.chapterIndex
            } else {
                nextNormalIndex = null
            }
        }
        return lookbackFloor
    }

    private fun V8ChapterMarkResult.isTailClusterSuspectReason(): Boolean {
        return state == V8ChapterMarkState.INCONCLUSIVE &&
            reasons.any { reason ->
                reason.contains("status=${V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED}") &&
                    (reason.contains("type=${V8PsbmtType.POSSIBLE_TAIL_CLUSTER}") ||
                        reason.contains("type=${V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT}") ||
                        reason.contains("type=${V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT}"))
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

    private data class PreparedChapterEval(
        val input: V8PsbmtInput,
        val state: V8PreBgeState,
        val cacheKey: String?
    )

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
            if (result.evidence["fastPathClean"] == true) add("v8 fastPathClean=true")
            if (result.evidence["ownCastClean"] == true) add("v8 ownCastClean=true")
            if (result.evidence["dualStrongWrong"] == true) add("v8 dualStrongWrong=true")
            if (result.evidence["fragmentSoup"] == true) add(V8TailBoundarySelector.FRAGMENT_SOUP_REASON)
            if (result.evidence["fragmentSoupSuspect"] == true) add("v8 fragmentSoupSuspect=true")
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
        private const val MIN_MIDDLE_DUPLICATE_COMPACT_CHARS = 800
        private const val DUPLICATE_MIDDLE_COMPACT_CHARS = 480
        private const val DUPLICATE_WINNOW_K = 240
        private const val DUPLICATE_WINNOW_W = 64
        private const val ROLLING_BASE = 1315423911L
        private const val MAX_WINNOW_CANDIDATES_PER_HASH = 8
        private const val MAX_DUPLICATE_SELF_REPEAT_RATIO = 0.35
        private const val TAIL_CLUSTER_MAX_GAP = 16
        private const val TAIL_CLUSTER_SPARSE_MAX_GAP = 64
        private const val TAIL_CLUSTER_PRE_LOOKBACK = 16
        private const val DUAL_CAST_MIN_SCORE = 2.2
        private const val DUAL_BIGRAM_MARGIN = 0.06
        private const val DUAL_SALIENT_RAW_MARGIN = 0.04
        private const val DUAL_SALIENT_RATIO_MARGIN = 0.18
        private const val DUAL_WORLD_FOREIGN_MIN = 3.0
        private const val DUAL_WORLD_OWN_MIN = 2.5
        private const val DUAL_SEMANTIC_MARGIN = 0.012
        private const val CLIFF_BASELINE_MIN_CHARS = 2_400
        private const val REFERENCE_PROFILE_CACHE_MAX_ENTRIES = 4
        private const val QUALITY_CACHE_MAX_ENTRIES = 512
        private const val ENTITY_CONTINUITY_SLICE_CHARS = 1400
        private const val ENTITY_CONTINUITY_MIN_BODY_CHARS = 1200
        private val OFFSET_REGEX = Regex("""\boffset=(\d+)\b""")
        private val V8_TYPE_REGEX = Regex("""\btype=([A-Z0-9_]+)\b""")
        private val CAST_OWN_REGEX = Regex("""\bv8 castOwn=([0-9.]+)\b""")
    }
}

data class V8SourceRunRequest(
    val title: String,
    val author: String,
    val sourceKey: String,
    val chapters: List<V8ChapterInput>,
    val markableChapterIndexes: Set<Int>? = null,
    val contextChapterIndexes: Set<Int> = emptySet(),
    val diagnosticSink: V8DiagnosticSink = V8DiagnosticSink.None,
    val memorySourceKey: String? = null
)

data class V8SourceRunResult(
    val title: String,
    val author: String,
    val sourceKey: String,
    val marks: List<V8ChapterMarkResult>,
    val planningMarks: List<V8ChapterMarkResult>,
    val needsFutureContextIndexes: Set<Int> = emptySet()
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
