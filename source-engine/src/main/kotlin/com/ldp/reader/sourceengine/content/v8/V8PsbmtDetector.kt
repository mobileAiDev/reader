package com.ldp.reader.sourceengine.content.v8
import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.content.STRICT_HTML_TAG_REGEX
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class V8PsbmtDetector(
    private val config: V8PsbmtConfig = V8PsbmtConfig(),
    private val semanticModel: V8SemanticModel = V8SparseSemanticModel(),
    maxResultCacheEntries: Int = 256,
    maxCleanCacheEntries: Int = 512
) {
    private val resultCacheEnabled = maxResultCacheEntries > 0
    private val resultCache = object : LinkedHashMap<String, V8PsbmtResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V8PsbmtResult>?): Boolean {
            return size > maxResultCacheEntries.coerceAtLeast(0)
        }
    }
    private val cleanCacheEnabled = maxCleanCacheEntries > 0
    private val cleanCache = object : LinkedHashMap<String, V8CleanText>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V8CleanText>?): Boolean {
            return size > maxCleanCacheEntries.coerceAtLeast(0)
        }
    }
    private val castContextCache = object : LinkedHashMap<String, V8CachedRefSignals>(32, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, V8CachedRefSignals>?
        ): Boolean {
            return size > 32
        }
    }

    fun detect(input: V8PsbmtInput): V8PsbmtResult {
        val startedAtMs = System.currentTimeMillis()
        val prepared = prepareOrFastPath(input, startedAtMs)
        return when (val outcome = prepared.outcome) {
            is V8PreBgeOutcome.Cached -> outcome.result
            is V8PreBgeOutcome.Terminal -> outcome.result
            is V8PreBgeOutcome.FastPath -> outcome.result
            is V8PreBgeOutcome.Ready -> detectPrepared(
                input = input,
                state = outcome.state,
                cacheKey = prepared.cacheKey,
                startedAtMs = startedAtMs
            )
        }
    }

    internal fun detectPrepared(
        input: V8PsbmtInput,
        state: V8PreBgeState,
        cacheKey: String?,
        startedAtMs: Long = System.currentTimeMillis()
    ): V8PsbmtResult {
        val current = state.current
        val references = state.references
        val castProfile = state.castProfile
        val refNarration = state.refNarration
        val bigramProfile = state.bigramProfile
        val salientProfile = state.salientProfile
        val worldFingerprint = state.worldFingerprint
        val currentNarration = state.currentNarration
        val narrationPersonFlip = state.narrationPersonFlip
        val currentCast = state.currentCast
        val wholeSalient = state.wholeSalient
        val wholeWorld = state.wholeWorld
        val titleKeywords = state.titleKeywords
        val hasTailSceneBreak = state.hasTailSceneBreak
        val midSpliceCandidate = state.midSpliceCandidate

        val futureCleanEntries = input.nextChapters
            .take(config.maxFutureChapters)
            .map { chapter -> chapter to clean(chapter.text, chapter.title) }
            .filter { (_, cleaned) -> cleaned.body.length >= config.minFutureChapterChars }
        val futureTexts = futureCleanEntries.map { (_, cleaned) -> cleaned.body }

        val semanticSpace = semanticModel.build(references, current.body, futureTexts, config)
        if (semanticSpace.referenceWindows.size < config.minReferenceWindows) {
            return terminal(V8PsbmtStatus.INSUFFICIENT_CONTEXT, V8PsbmtType.INSUFFICIENT_CONTEXT, current, startedAtMs)
                .also { result -> cacheKey?.let { key -> cacheResult(key, result) } }
        }

        val identitySketch = semanticSpace.referenceIdentityNgrams?.let { cached ->
            V8IdentitySketch.buildFromCached(cached, semanticSpace.idf, config)
        } ?: V8IdentitySketch.build(references, semanticSpace.idf, config)
        if (!identitySketch.hasAtLeastTerms(config.minIdentitySketchTerms)) {
            return terminal(V8PsbmtStatus.INSUFFICIENT_CONTEXT, V8PsbmtType.INSUFFICIENT_CONTEXT, current, startedAtMs)
                .also { result -> cacheKey?.let { key -> cacheResult(key, result) } }
        }

        val support = V8Support(semanticSpace, identitySketch, config)
        val calibration = calibrateReference(support, semanticSpace.referenceWindows)
        val currentWindows = boundedSemanticWindows(current.body)
            .map { window ->
                window.withSupport(
                    support = support.membership(window.text),
                    identity = support.identity(window.text),
                    semantic = support.semantic(window.text)
                )
            }
        val fragmentSoup = V8FragmentCoherenceAnalyzer.analyze(
            chapterTitle = input.current.title,
            cleanedBody = current.body,
            keptLines = current.keptLines,
            keptLineOffsets = current.keptLineOffsets,
            castProfile = castProfile,
            worldFingerprint = worldFingerprint,
            salientProfile = salientProfile,
            semanticSpace = semanticSpace,
            peerMedianLength = input.peerMedianLength
        )

        var wantedFuture = midSpliceCandidate != null
        val futureLazy = lazy(LazyThreadSafetyMode.NONE) {
            if (futureTexts.isEmpty()) {
                V8FutureEvidence.Unavailable
            } else {
                buildFutureEvidence(
                    futureTexts = futureTexts,
                    futureCleanEntries = futureCleanEntries,
                    support = support,
                    calibration = calibration,
                    castProfile = castProfile,
                    worldFingerprint = worldFingerprint,
                    refNarration = refNarration,
                    peerMedianLength = input.peerMedianLength
                )
            }
        }
        val midSpliceEval = if (midSpliceCandidate != null) {
            evaluateMidSplice(
                midSplice = midSpliceCandidate,
                currentText = current.body,
                currentWindows = currentWindows,
                future = futureLazy.value,
                support = support,
                calibration = calibration,
                castProfile = castProfile,
                worldFingerprint = worldFingerprint,
                futureTexts = futureTexts,
                wholeSalientRatio = wholeSalient.ratio,
                wholeCastOwnScore = currentCast?.ownScore ?: 0.0,
                wholeForeignLeadScore = currentCast?.foreignLeadScore ?: 0.0,
                hasTailSceneBreak = hasTailSceneBreak,
                titleKeywords = titleKeywords,
                fragmentSoup = fragmentSoup
            )
        } else {
            V8MidSpliceEvalResult.NONE
        }
        val candidates = scanCandidates(
            text = current.body,
            currentWindows = currentWindows,
            support = support,
            calibration = calibration,
            futureTextsNotEmpty = futureTexts.isNotEmpty(),
            futureLazy = futureLazy,
            castProfile = castProfile,
            worldFingerprint = worldFingerprint,
            wholeSalientRatio = wholeSalient.ratio,
            wholeCastOwnScore = currentCast?.ownScore ?: 0.0,
            wholeForeignLeadScore = currentCast?.foreignLeadScore ?: 0.0,
            hasTailSceneBreak = hasTailSceneBreak,
            titleKeywords = titleKeywords,
            fragmentSoup = fragmentSoup,
            onNeedFuture = { wantedFuture = true }
        )
        val whole = wholeChapter(
            currentText = current.body,
            windows = currentWindows,
            futureLazy = futureLazy,
            calibration = calibration,
            support = support,
            castProfile = castProfile,
            currentCast = currentCast,
            refNarration = refNarration,
            bigramProfile = bigramProfile,
            salientProfile = salientProfile,
            wholeSalient = wholeSalient,
            worldFingerprint = worldFingerprint,
            wholeWorld = wholeWorld,
            futureTexts = futureTexts,
            narrationPersonFlip = narrationPersonFlip,
            midSplicePresent = midSpliceCandidate != null,
            midSpliceConfirmed = midSpliceEval.confirmed,
            hasTailSceneBreak = hasTailSceneBreak,
            titleKeywords = titleKeywords,
            fragmentSoup = fragmentSoup,
            onNeedFuture = { wantedFuture = true }
        )
        val initialDecision = decide(candidates, whole, midSpliceCandidate, midSpliceEval, fragmentSoup)
        if (initialDecision.status != V8PsbmtStatus.NORMAL) {
            wantedFuture = true
        }
        val decision = if (initialDecision.status != V8PsbmtStatus.NORMAL &&
            !futureLazy.isInitialized() &&
            futureTexts.isNotEmpty()
        ) {
            val realFuture = lazyOf(futureLazy.value)
            val updatedWhole = wholeChapter(
                currentText = current.body,
                windows = currentWindows,
                futureLazy = realFuture,
                calibration = calibration,
                support = support,
                castProfile = castProfile,
                currentCast = currentCast,
                refNarration = refNarration,
                bigramProfile = bigramProfile,
                salientProfile = salientProfile,
                wholeSalient = wholeSalient,
                worldFingerprint = worldFingerprint,
                wholeWorld = wholeWorld,
                futureTexts = futureTexts,
                narrationPersonFlip = narrationPersonFlip,
                midSplicePresent = midSpliceCandidate != null,
                midSpliceConfirmed = midSpliceEval.confirmed,
                hasTailSceneBreak = hasTailSceneBreak,
                titleKeywords = titleKeywords,
                fragmentSoup = fragmentSoup,
                onNeedFuture = { wantedFuture = true }
            )
            decide(candidates, updatedWhole, midSpliceCandidate, midSpliceEval, fragmentSoup)
        } else {
            initialDecision
        }

        return V8PsbmtResult(
            status = decision.status,
            type = decision.type,
            offset = decision.offset,
            confidence = decision.confidence,
            cleanedLength = current.body.length,
            removedChars = current.removedChars,
            noiseRatio = current.noiseRatio,
            ms = System.currentTimeMillis() - startedAtMs,
            evidence = decision.evidence,
            candidates = candidates.sortedByDescending { candidate -> candidate.score }.take(config.maxReturnedCandidates),
            needsFutureContext = wantedFuture && futureTexts.isEmpty()
        ).also { result -> cacheKey?.let { key -> cacheResult(key, result) } }
    }

    internal fun tryStrictCleanFastPath(input: V8PsbmtInput): V8PsbmtResult? {
        val prepared = prepareOrFastPath(input)
        return when (val outcome = prepared.outcome) {
            is V8PreBgeOutcome.FastPath -> outcome.result
            is V8PreBgeOutcome.Cached -> outcome.result.takeIf { it.status == V8PsbmtStatus.NORMAL }
            is V8PreBgeOutcome.Terminal,
            is V8PreBgeOutcome.Ready -> null
        }
    }

    internal fun prepareOrFastPath(
        input: V8PsbmtInput,
        startedAtMs: Long = System.currentTimeMillis()
    ): V8PreparedCheck {
        val cacheKey = if (resultCacheEnabled) input.cacheKey() else null
        if (cacheKey != null) {
            synchronized(resultCache) {
                resultCache[cacheKey]?.let { cached ->
                    return V8PreparedCheck(
                        outcome = V8PreBgeOutcome.Cached(
                            cached.copy(
                                ms = System.currentTimeMillis() - startedAtMs,
                                cacheHit = true
                            )
                        ),
                        cacheKey = cacheKey
                    )
                }
            }
        }
        val (outcome, skipReason) = preparePreBgeOrFastPath(input, startedAtMs)
        when (outcome) {
            is V8PreBgeOutcome.Terminal -> cacheKey?.let { key -> cacheResult(key, outcome.result) }
            is V8PreBgeOutcome.FastPath -> cacheKey?.let { key -> cacheResult(key, outcome.result) }
            is V8PreBgeOutcome.Cached,
            is V8PreBgeOutcome.Ready -> Unit
        }
        return V8PreparedCheck(outcome = outcome, cacheKey = cacheKey, fastPathSkipReason = skipReason)
    }

    private fun preparePreBgeOrFastPath(
        input: V8PsbmtInput,
        startedAtMs: Long
    ): Pair<V8PreBgeOutcome, String?> {
        val current = clean(input.current.text, input.current.title)
        if (current.body.length < config.minCurrentChars || current.noiseRatio > config.maxNoiseRatio) {
            return V8PreBgeOutcome.Terminal(
                terminal(V8PsbmtStatus.SOURCE_QUALITY_PROBLEM, V8PsbmtType.SOURCE_QUALITY_PROBLEM, current, startedAtMs)
            ) to null
        }

        val allCleanRefs = input.previousChapters
            .filter { chapter -> chapter.trusted }
            .map { chapter -> clean(chapter.text, chapter.title).body.take(config.maxReferenceCharsPerChapter) }
            .filter { text -> text.length >= config.minReferenceChapterChars }
        if (allCleanRefs.size < config.minReferenceChapters) {
            return V8PreBgeOutcome.Terminal(
                terminal(V8PsbmtStatus.INSUFFICIENT_CONTEXT, V8PsbmtType.INSUFFICIENT_CONTEXT, current, startedAtMs)
            ) to null
        }
        val references = selectEvenlySpacedItems(allCleanRefs, config.maxReferenceChapters)

        val refSignals by lazy(LazyThreadSafetyMode.NONE) {
            val profileRefs = if (input.allReferenceTexts.isNotEmpty()) {
                input.allReferenceTexts
                    .map { text -> clean(text, "").body.take(config.maxReferenceCharsPerChapter) }
                    .filter { text -> text.length >= config.minReferenceChapterChars }
                    .ifEmpty { allCleanRefs }
            } else {
                allCleanRefs
            }
            cachedCastAndNarration(profileRefs, input.castProfileOverride)
        }
        val castProfile = input.castProfileOverride ?: refSignals.castProfile
        val refNarration = input.narrationStyleOverride ?: refSignals.narrationStyle
        val bigramProfile = input.bigramProfileOverride ?: refSignals.bigramProfile
        val salientProfile = input.salientProfileOverride ?: refSignals.salientProfile
        val worldFingerprint = input.worldFingerprintOverride ?: refSignals.worldFingerprint
        val currentNarration = V8NarrationStyle.analyze(current.body)
        val narrationPersonFlip = V8NarrationStyle.isPersonFlip(refNarration, currentNarration)
        val currentCast = if (castProfile.reliable) castProfile.match(current.body) else null
        val wholeSalient = if (salientProfile.reliable) salientProfile.score(current.body) else V8SalientScore(0.0, 0.0)
        val wholeWorld = worldFingerprint.match(current.body)
        val titleKeywords = extractTitleKeywords(input.current.title)
        val hasTailSceneBreak = hasTailSceneBreak(current.sceneBreakOffsets, current.body.length)
        val embeddedHeadingOffsets = current.embeddedHeadingOffsets.filter { offset ->
            offset >= 200 && (current.body.length - offset) >= 300
        }
        val midSpliceCandidate = if (config.safeSuffixLowRatio == 0.0 && current.body.length >= 600) {
            if (salientProfile.reliable) {
                V8SalientNgramProfile.scanMidChapterSplice(
                    text = current.body,
                    salientProfile = salientProfile,
                    castProfile = castProfile,
                    embeddedHeadingOffsets = embeddedHeadingOffsets
                )?.let { V8MidSpliceEvalInput.fromSalient(it) }
            } else if (bigramProfile.reliable) {
                V8BigramProfile.scanMidChapterSplice(
                    text = current.body,
                    refProfile = bigramProfile,
                    castProfile = castProfile,
                    embeddedHeadingOffsets = embeddedHeadingOffsets
                )?.let { V8MidSpliceEvalInput.fromLegacy(it) }
            } else {
                null
            }
        } else {
            null
        }

        val fastPathEval = evaluateStrictCleanFastPath(
            input = input,
            current = current,
            references = references,
            castProfile = castProfile,
            refNarration = refNarration,
            salientProfile = salientProfile,
            worldFingerprint = worldFingerprint,
            currentNarration = currentNarration,
            narrationPersonFlip = narrationPersonFlip,
            currentCast = currentCast,
            wholeSalient = wholeSalient,
            hasTailSceneBreak = hasTailSceneBreak,
            embeddedHeadingOffsets = embeddedHeadingOffsets,
            midSpliceCandidate = midSpliceCandidate,
            startedAtMs = startedAtMs
        )
        fastPathEval.result?.let { fastResult ->
            return V8PreBgeOutcome.FastPath(fastResult) to null
        }

        return V8PreBgeOutcome.Ready(
            V8PreBgeState(
                current = current,
                references = references,
                castProfile = castProfile,
                refNarration = refNarration,
                bigramProfile = bigramProfile,
                salientProfile = salientProfile,
                worldFingerprint = worldFingerprint,
                currentNarration = currentNarration,
                narrationPersonFlip = narrationPersonFlip,
                currentCast = currentCast,
                wholeSalient = wholeSalient,
                wholeWorld = wholeWorld,
                titleKeywords = titleKeywords,
                hasTailSceneBreak = hasTailSceneBreak,
                embeddedHeadingOffsets = embeddedHeadingOffsets,
                midSpliceCandidate = midSpliceCandidate
            )
        ) to fastPathEval.skipReason
    }

    private fun evaluateStrictCleanFastPath(
        input: V8PsbmtInput,
        current: V8CleanText,
        references: List<String>,
        castProfile: V8BookCastProfile,
        refNarration: V8NarrationStyle,
        salientProfile: V8SalientNgramProfile,
        worldFingerprint: V8WorldFingerprint,
        currentNarration: V8NarrationStyle,
        narrationPersonFlip: Boolean,
        currentCast: V8CastChapterMatch?,
        wholeSalient: V8SalientScore,
        hasTailSceneBreak: Boolean,
        embeddedHeadingOffsets: List<Int>,
        midSpliceCandidate: V8MidSpliceEvalInput?,
        startedAtMs: Long
    ): V8FastPathEval {
        if (config.safeSuffixLowRatio != 0.0) return V8FastPathEval(null, "safeSuffix")
        if (references.size < config.minReferenceChapters || current.body.length < FAST_PATH_MIN_CURRENT_CHARS) {
            return V8FastPathEval(null, "short")
        }
        if (!castProfile.reliable || castProfile.protagonists.isEmpty()) return V8FastPathEval(null, "castUnrel")
        if (narrationPersonFlip ||
            (refNarration.reliable && refNarration.firstPersonRatio >= 0.45) ||
            (currentNarration.reliable && currentNarration.firstPersonRatio >= 0.45)
        ) {
            return V8FastPathEval(null, "narration")
        }
        val isLengthCliff = input.peerMedianLength != null &&
            input.peerMedianLength >= 800 &&
            current.body.length < (input.peerMedianLength * 70) / 100
        if (isLengthCliff && current.body.length < FAST_PATH_CLIFF_OVERRIDE_MIN_CHARS) {
            return V8FastPathEval(null, "cliff")
        }
        if (embeddedHeadingOffsets.isNotEmpty()) return V8FastPathEval(null, "embedHead")
        if (hasTailSceneBreak) return V8FastPathEval(null, "sceneBreak")
        if (midSpliceCandidate != null) return V8FastPathEval(null, "midSplice")
        val minWholeOwnScore = if (isLengthCliff) maxOf(config.castProtectMinOwnScore, 3.2) else config.castProtectMinOwnScore
        if (currentCast == null ||
            currentCast.protagonistHits < 1 ||
            currentCast.ownScore < minWholeOwnScore
        ) {
            return V8FastPathEval(null, if (isLengthCliff) "cliff" else "wholeCast")
        }

        var refWindowCount = 0
        for (ref in references) {
            refWindowCount += v8SlidingWindows(
                ref.take(5_000),
                config.windowSize,
                config.windowStride,
                config.minWindowChars
            ).size
            if (refWindowCount >= config.minReferenceWindows) break
        }
        if (refWindowCount < config.minReferenceWindows) return V8FastPathEval(null, "refWin")

        val body = current.body
        val len = body.length
        val tailStart = (len - maxOf(400, (len * 38) / 100)).coerceAtLeast(0)
        val tailSlice = body.substring(tailStart)
        val tailCast = castProfile.match(tailSlice)
        if (tailCast.protagonistHits < 1 || tailCast.ownScore < config.castProtectMinBodyOwnScore) {
            return V8FastPathEval(null, "tailCast")
        }

        val deepTailStart = (len - maxOf(320, (len * 25) / 100)).coerceAtLeast(0)
        val deepTailCast = castProfile.match(body.substring(deepTailStart))
        val deepTailProtagOk = deepTailCast.protagonistHits >= 1 &&
            deepTailCast.foreignLeadScore < config.castWholeStrongForeignLead
        val deepTailSupportOk = !isLengthCliff &&
            deepTailCast.ownScore >= config.castProtectMinBodyOwnScore &&
            deepTailCast.foreignLeadScore < 2.0 &&
            tailCast.protagonistHits >= 1 &&
            (tailCast.ownScore >= 3.2 || currentCast.ownScore >= 4.1)
        if (!deepTailProtagOk && !deepTailSupportOk) {
            return V8FastPathEval(null, if (isLengthCliff) "cliff" else "deepTail")
        }

        if (v8RepeatedNgramRatio(body) < config.fragmentRepeatRatio) return V8FastPathEval(null, "repeat")
        if (isLengthCliff && v8RepeatedNgramRatio(tailSlice) < config.fragmentRepeatRatio) {
            return V8FastPathEval(null, "cliff")
        }

        val fastSoup = V8FragmentCoherenceAnalyzer.analyze(
            chapterTitle = input.current.title,
            cleanedBody = body,
            keptLines = current.keptLines,
            keptLineOffsets = current.keptLineOffsets,
            castProfile = castProfile,
            worldFingerprint = worldFingerprint,
            salientProfile = salientProfile,
            semanticSpace = null,
            peerMedianLength = input.peerMedianLength
        )
        val abruptEnding = fastSoup.abruptEnding ||
            (current.keptLines.lastOrNull()?.let { V8FragmentCoherenceAnalyzer.isAbruptEndingLine(it) } == true)
        val soupSkipReason = when {
            fastSoup.confirmed -> "soupConfirm"
            fastSoup.suspect -> "soupSuspect"
            abruptEnding -> "abrupt"
            fastSoup.hardBreak && (isLengthCliff || !deepTailProtagOk || tailCast.ownScore < 3.2) ->
                if (isLengthCliff) "cliff" else "hardBreak"
            else -> null
        }
        if (soupSkipReason != null) return V8FastPathEval(null, soupSkipReason)

        return V8FastPathEval(
            result = V8PsbmtResult(
                status = V8PsbmtStatus.NORMAL,
                type = V8PsbmtType.NONE,
                offset = null,
                confidence = 1.0,
                cleanedLength = body.length,
                removedChars = current.removedChars,
                noiseRatio = current.noiseRatio,
                ms = System.currentTimeMillis() - startedAtMs,
                evidence = mapOf(
                    "fastPathClean" to true,
                    "ownCastClean" to true,
                    "wholeCastOwnScore" to currentCast.ownScore,
                    "wholeSalientRatio" to wholeSalient.ratio,
                    "deepTailProtagonistHits" to deepTailCast.protagonistHits
                ),
                candidates = emptyList()
            )
        )
    }

    internal fun cleanBody(raw: String, chapterTitle: String = ""): String {
        return clean(raw, chapterTitle).body
    }

    private fun cachedCastAndNarration(
        references: List<String>,
        castOverride: V8BookCastProfile?
    ): V8CachedRefSignals {
        val key = references.joinToString("\u0000") + "\u0001" + (castOverride?.cacheSignature.orEmpty())
        synchronized(castContextCache) {
            castContextCache[key]?.let { cached -> return cached }
        }
        val cast = castOverride ?: V8BookCastProfile.build(references)
        val knownNames = cast.members.mapTo(HashSet(cast.members.size * 2)) { it.name }
        val built = V8CachedRefSignals(
            castProfile = cast,
            narrationStyle = V8NarrationStyle.combine(references),
            bigramProfile = V8BigramProfile.build(references),
            salientProfile = V8SalientNgramProfile.build(references),
            worldFingerprint = V8WorldFingerprint.build(references, knownNames)
        )
        synchronized(castContextCache) {
            castContextCache[key] = built
        }
        return built
    }

    private fun evaluateMidSplice(
        midSplice: V8MidSpliceEvalInput?,
        currentText: String,
        currentWindows: List<V8Window>,
        future: V8FutureEvidence,
        support: V8Support,
        calibration: V8Calibration,
        castProfile: V8BookCastProfile,
        worldFingerprint: V8WorldFingerprint,
        futureTexts: List<String>,
        wholeSalientRatio: Double,
        wholeCastOwnScore: Double,
        wholeForeignLeadScore: Double,
        hasTailSceneBreak: Boolean,
        titleKeywords: List<String>,
        fragmentSoup: V8FragmentSoupResult = V8FragmentSoupResult(confirmed = false, suspect = false)
    ): V8MidSpliceEvalResult {
        if (midSplice == null) return V8MidSpliceEvalResult.NONE
        if (calibration.semanticMedian < config.minDualWrongSemanticMedian) return V8MidSpliceEvalResult.NONE

        val postWins = currentWindows.filter { window -> window.end > midSplice.offset }
        val postFutureSupport = future.suffixSupport(postWins, support)
        val postFutureId = future.suffixIdentitySupport(postWins)
        val futureTailCorrupted = futureTexts.isNotEmpty() && (
            (midSplice.foreignLeadName != null &&
                futureTexts.any { text -> text.contains(midSplice.foreignLeadName) }) ||
                (castProfile.reliable && !castProfile.hasBodyOwnCast(futureTexts.first()))
            )
        if (!futureTailCorrupted && isFutureRescue(future, postFutureSupport, postFutureId, calibration)) {
            return V8MidSpliceEvalResult.NONE
        }

        val postSemLowRatio = if (postWins.isNotEmpty()) {
            postWins.count { window -> window.semantic < calibration.semanticLowThreshold }.toDouble() / postWins.size
        } else {
            0.0
        }
        val postIdLowRatio = if (postWins.isNotEmpty()) {
            postWins.count { window -> window.identity < calibration.identityLowThreshold }.toDouble() / postWins.size
        } else {
            0.0
        }
        val nonConstantSemantic = calibration.semanticMedian < 0.999 || postSemLowRatio > 0.0

        val sufWorld = worldFingerprint.tailSliceScore(currentText, midSplice.offset)
        val tailGuard = evaluateV5TailProtection(
            text = currentText,
            offset = midSplice.offset,
            foreignLeadScore = midSplice.foreignLeadScore,
            wholeForeignLeadScore = wholeForeignLeadScore,
            wholeSalientRatio = wholeSalientRatio,
            wholeCastOwnScore = wholeCastOwnScore,
            castProfile = castProfile,
            sufWorld = sufWorld,
            hasTailSceneBreak = hasTailSceneBreak,
            titleKeywords = titleKeywords
        )

        val prefWins = currentWindows.filter { window -> window.end <= midSplice.offset + 96 || window.start < midSplice.offset }
        val bgePMed = if (prefWins.isNotEmpty()) prefWins.map { it.semantic }.median() else calibration.semanticMedian
        val bgeSMed = if (postWins.isNotEmpty()) postWins.map { it.semantic }.median() else calibration.semanticMedian
        val bgeDrop = (bgePMed - bgeSMed).coerceIn(-0.15, 0.30)
        val bgeBaseDrop = (calibration.semanticMedian - bgeSMed).coerceIn(-0.08, 0.25)

        val sufOwn = if (castProfile.reliable) ln(1.0 + midSplice.suffixOwnScore) else 0.0
        val prefOwn = if (castProfile.reliable) ln(1.0 + midSplice.prefixOwnScore) else 0.0
        val sufFl = if (castProfile.reliable) midSplice.foreignLeadScore else 0.0
        val sufZero = if (midSplice.suffixZeroWithPrefixCast) 1.0 else 0.0
        val salPRat = midSplice.prefixRatio.coerceIn(0.0, 3.0)
        val salSRat = midSplice.suffixRatio.coerceIn(0.0, 3.0)
        val salDrop = (midSplice.prefixRatio - midSplice.suffixRatio).coerceIn(-1.5, 2.5)
        val salSRaw = midSplice.suffixRawCosine.coerceIn(0.0, 1.0)
        val salSelfCos = midSplice.selfCosine.coerceIn(0.0, 1.0)
        val w1SufOwn = ln(1.0 + sufWorld.ownWorldScore)
        val w1SufFall = sufWorld.foreignWorldAllScore

        val useFullBge = calibration.semanticMedian >= BGE_DENSE_MIN_MEDIAN
        val logit = if (useFullBge) {
            3.227 -
                0.45 -
                0.746 * sufOwn -
                0.131 * prefOwn +
                0.212 * sufFl +
                2.549 * sufZero +
                0.386 * salPRat -
                2.550 * salSRat +
                2.061 * salDrop -
                0.705 * salSRaw -
                21.535 * salSelfCos -
                1.081 * w1SufOwn +
                0.249 * w1SufFall +
                4.5 * bgeDrop +
                2.5 * bgeBaseDrop +
                1.30 * postSemLowRatio
        } else {
            3.227 -
                0.746 * sufOwn -
                0.131 * prefOwn +
                0.212 * sufFl +
                2.549 * sufZero +
                0.386 * salPRat -
                2.550 * salSRat +
                2.061 * salDrop -
                0.705 * salSRaw -
                21.535 * salSelfCos -
                1.081 * w1SufOwn +
                0.249 * w1SufFall
        }
        val prob = sigmoid(logit)
        val thrStrong = if (useFullBge) MID_FUSION_STRONG_THRESHOLD_8B else MID_FUSION_STRONG_THRESHOLD_6B
        val thrSuspect = if (useFullBge) MID_FUSION_SUSPECT_THRESHOLD_8B else MID_FUSION_SUSPECT_THRESHOLD_6B

        val hasSuffixCorroboration = if (useFullBge) {
            (postSemLowRatio >= 0.20 && (!calibration.identityReliable || postIdLowRatio >= 0.25)) ||
                (calibration.identityReliable && postIdLowRatio >= 0.45 && (postSemLowRatio >= 0.14 || bgeDrop >= 0.012)) ||
                (midSplice.foreignLeadScore >= 3.5 && (postSemLowRatio >= 0.14 || postIdLowRatio >= 0.25 || midSplice.selfCosine <= 0.10)) ||
                midSplice.suffixPersonFlip ||
                (midSplice.selfCosine <= 0.065 && midSplice.suffixRatio <= 0.22 && (postSemLowRatio >= 0.14 || postIdLowRatio >= 0.30))
        } else {
            postSemLowRatio >= 0.20 ||
                (calibration.identityReliable && postIdLowRatio >= 0.40) ||
                midSplice.foreignLeadScore >= 3.0 ||
                midSplice.suffixPersonFlip
        }
        val suffixStillBookLike = midSplice.suffixRatio >= 0.36 &&
            midSplice.foreignLeadScore < 3.0 &&
            postSemLowRatio < 0.60

        val strongSameBookPovSuffix = isStrongSameBookPovSuffix(
            prefixRatio = midSplice.prefixRatio,
            suffixRatio = midSplice.suffixRatio,
            suffixRawCosine = midSplice.suffixRawCosine,
            selfCosine = midSplice.selfCosine,
            wholeCastOwnScore = wholeCastOwnScore,
            foreignLeadScore = midSplice.foreignLeadScore,
            suffixPersonFlip = midSplice.suffixPersonFlip,
            embeddedHeading = midSplice.embeddedHeading,
            postSemLowRatio = postSemLowRatio
        )

        val strongOwnTransitionBlocked = wholeCastOwnScore >= 12.0 &&
            wholeSalientRatio >= 0.65 &&
            midSplice.foreignLeadScore == 0.0 &&
            !midSplice.suffixPersonFlip &&
            postSemLowRatio < 0.28 &&
            (!calibration.identityReliable || postIdLowRatio < 0.50)

        val legacyTripleGate = nonConstantSemantic &&
            !suffixStillBookLike &&
            !strongSameBookPovSuffix &&
            !strongOwnTransitionBlocked &&
            midSplice.salientOrTripleGate &&
            (postSemLowRatio >= 0.14 || midSplice.foreignLeadScore >= 2.5 || midSplice.suffixPersonFlip) &&
            (postSemLowRatio >= 0.25 ||
                (calibration.identityReliable && postIdLowRatio >= 0.45 && postSemLowRatio >= 0.14) ||
                midSplice.suffixPersonFlip ||
                (midSplice.selfCosine <= 0.080 && postSemLowRatio >= 0.20))

        val fusionAllowsConfirm = nonConstantSemantic &&
            config.safeSuffixLowRatio == 0.0 &&
            !tailGuard.protected &&
            !suffixStillBookLike &&
            !strongSameBookPovSuffix &&
            !strongOwnTransitionBlocked &&
            hasSuffixCorroboration
        val spatialTakeoverConfirmed = midSplice.spatialCastTakeover &&
            !strongSameBookPovSuffix &&
            (midSplice.selfCosine <= 0.11 ||
                postSemLowRatio >= 0.20 ||
                (calibration.identityReliable && postIdLowRatio >= 0.35))
        val noSoupSignal = !fragmentSoup.confirmed && !fragmentSoup.suspect
        val suffixLen = (currentText.length - midSplice.offset).coerceAtLeast(0)
        val latePostscriptTailBlocked = noSoupSignal &&
            !midSplice.embeddedHeading &&
            currentText.length >= 1600 &&
            midSplice.offset * 100 >= currentText.length * 72 &&
            suffixLen <= 650 &&
            wholeCastOwnScore >= 6.0 &&
            midSplice.foreignLeadScore < 4.5
        val zeroForeignFlashbackBlocked = noSoupSignal &&
            !midSplice.embeddedHeading &&
            !midSplice.suffixPersonFlip &&
            midSplice.foreignLeadScore == 0.0 &&
            wholeForeignLeadScore == 0.0 &&
            wholeCastOwnScore >= 3.5 &&
            sufWorld.foreignWorldAllScore < 2.5

        val confirmed = if ((tailGuard.protected && !midSplice.embeddedHeading) ||
            latePostscriptTailBlocked ||
            zeroForeignFlashbackBlocked
        ) {
            false
        } else {
            spatialTakeoverConfirmed ||
                midSplice.embeddedHeading ||
                (fusionAllowsConfirm && prob >= thrStrong) ||
                (!tailGuard.protected && legacyTripleGate)
        }
        val suspect = !confirmed &&
            !latePostscriptTailBlocked &&
            (!zeroForeignFlashbackBlocked || postSemLowRatio >= 0.65) &&
            fusionAllowsConfirm &&
            prob >= thrSuspect
        return V8MidSpliceEvalResult(
            confirmed = confirmed,
            suspect = suspect,
            fusionProb = prob,
            fusionLogit = logit,
            tailProtected = tailGuard.protected,
            tailProtectReason = tailGuard.reason,
            sufWorldOwn = sufWorld.ownWorldScore,
            sufWorldForeignAll = sufWorld.foreignWorldAllScore
        )
    }

    private fun cacheResult(cacheKey: String, result: V8PsbmtResult) {
        synchronized(resultCache) {
            resultCache[cacheKey] = result.copy(cacheHit = false)
        }
    }

    private fun scanCandidates(
        text: String,
        currentWindows: List<V8Window>,
        support: V8Support,
        calibration: V8Calibration,
        futureTextsNotEmpty: Boolean,
        futureLazy: Lazy<V8FutureEvidence>,
        castProfile: V8BookCastProfile,
        worldFingerprint: V8WorldFingerprint,
        wholeSalientRatio: Double,
        wholeCastOwnScore: Double,
        wholeForeignLeadScore: Double,
        hasTailSceneBreak: Boolean,
        titleKeywords: List<String>,
        fragmentSoup: V8FragmentSoupResult = V8FragmentSoupResult(confirmed = false, suspect = false),
        onNeedFuture: () -> Unit = {}
    ): List<V8Candidate> {
        val offsets = candidateOffsets(text)
        val bucketPrefixCache = HashMap<Int, Pair<Double, Double>>()
        val prefixCastCache = HashMap<Int, V8CastChapterMatch>()
        val suffixCastCache = HashMap<Int, V8CastChapterMatch>()
        return offsets.mapNotNull { offset ->
            if (offset >= text.length) return@mapNotNull null
            val postWindows = currentWindows
                .filter { window ->
                    window.start < offset + config.maxSuffixChars &&
                        window.end > offset &&
                        window.end - max(window.start, offset) >= config.minPostWindowOverlap
                }
                .take(config.maxSuffixWindows)
            if (postWindows.sumOf { window -> window.end - window.start } < config.minSuffixChars) return@mapNotNull null

            val suffixText = text.substring(offset, min(text.length, offset + config.maxFragmentChars))
            val suffixSupports = postWindows.map { window -> window.support }
            val suffixSemantics = postWindows.map { window -> window.semantic }
            val suffixIdentities = postWindows.map { window -> window.identity }
            val suffixMedian = suffixSupports.median()
            val suffixSemanticMedian = suffixSemantics.median()
            val suffixIdentityMedian = suffixIdentities.median()
            val suffixLowRatio = suffixSupports.count { value -> value < calibration.lowThreshold }
                .toDouble() / suffixSupports.size.coerceAtLeast(1)
            val suffixSemanticLowRatio = suffixSemantics.count { value -> value < calibration.semanticLowThreshold }
                .toDouble() / suffixSemantics.size.coerceAtLeast(1)
            val longestLowRun = suffixSupports.longestRun { value -> value < calibration.lowThreshold }
            val suffixIdentityLowRatio = suffixIdentities.count { value -> value < calibration.identityLowThreshold }
                .toDouble() / suffixIdentities.size.coerceAtLeast(1)
            val localRupture = localRupture(text, offset)
            val suffixRepeatRatio = v8RepeatedNgramRatio(suffixText)
            val rawFragmentTail = offset <= config.maxFragmentOffset &&
                suffixText.length >= config.minFragmentChars &&
                suffixRepeatRatio <= config.fragmentRepeatRatio &&
                localRupture >= config.fragmentLocalRupture &&
                !isDialogueContinuationSplit(text, offset)
            val postOffsetDiverges = suffixLowRatio >= config.fragmentCorroborationLowRatio ||
                suffixSemanticMedian < calibration.semanticLowThreshold ||
                (calibration.identityReliable &&
                    suffixIdentityLowRatio >= config.fragmentCorroborationIdentityLowRatio &&
                    suffixIdentityMedian < calibration.identityLowThreshold)
            val fragmentTail = rawFragmentTail && postOffsetDiverges
            val candidateNeedsFutureSignal = suffixLowRatio >= config.tailClusterLowRatio ||
                (suffixSemanticLowRatio >= config.tailClusterLowRatio &&
                    (!calibration.identityReliable || suffixIdentityLowRatio >= config.tailClusterIdentityLowRatio)) ||
                suffixMedian < calibration.normalThreshold ||
                fragmentTail ||
                (castProfile.reliable &&
                    text.length - offset >= config.castSpliceMinSuffixChars &&
                    calibration.semanticMedian >= config.minDualWrongSemanticMedian &&
                    calibration.identityReliable &&
                    suffixIdentityLowRatio >= 0.45 &&
                    (suffixSemanticLowRatio >= 0.25 || suffixIdentityLowRatio >= 0.40))
            if (candidateNeedsFutureSignal) {
                onNeedFuture()
            }
            val needFutureAtOffset = futureTextsNotEmpty && (
                suffixLowRatio >= config.tailClusterLowRatio ||
                    suffixSemanticLowRatio >= config.tailClusterLowRatio ||
                    suffixLowRatio > config.safeSuffixLowRatio ||
                    suffixMedian < calibration.normalThreshold ||
                    fragmentTail ||
                    (castProfile.reliable &&
                        text.length - offset >= config.castSpliceMinSuffixChars &&
                        calibration.semanticMedian >= config.minDualWrongSemanticMedian &&
                        calibration.identityReliable &&
                        suffixIdentityLowRatio >= 0.45 &&
                        (suffixSemanticLowRatio >= 0.25 || suffixIdentityLowRatio >= 0.40))
                )
            val future = if (needFutureAtOffset) futureLazy.value else V8FutureEvidence.Unavailable
            val futureSupport = future.suffixSupport(postWindows, support)
            val futureIdentitySupport = future.suffixIdentitySupport(postWindows)
            val futureRescue = isFutureRescue(future, futureSupport, futureIdentitySupport, calibration) &&
                !(fragmentTail && future.fragmentRisk)
            val tailRisk = !future.trusted &&
                future.available &&
                futureSupport >= config.tailClusterFutureThreshold &&
                (
                    futureSupport > suffixSemanticMedian + config.tailClusterSemanticGain ||
                        (calibration.identityReliable &&
                            futureIdentitySupport >= calibration.futureIdentityThreshold &&
                            suffixIdentityMedian < calibration.identityLowThreshold)
                    ) &&
                (
                    suffixLowRatio >= config.tailClusterLowRatio ||
                        (suffixSemanticLowRatio >= config.tailClusterLowRatio &&
                            (!calibration.identityReliable || suffixIdentityLowRatio >= config.tailClusterIdentityLowRatio))
                    )
            val rawSuffixSafe = suffixLowRatio <= config.safeSuffixLowRatio &&
                suffixMedian >= calibration.lowThreshold &&
                (futureRescue || suffixMedian >= calibration.normalThreshold)
            val persistentLow = suffixLowRatio >= config.wrongSuffixLowRatio &&
                longestLowRun >= config.wrongLongestLowRun
            val suffixAbsolutelyLow = suffixMedian < calibration.lowThreshold && persistentLow
            val baseSuffixDualStrongLow = postWindows.size >= 2 &&
                suffixSemanticMedian < calibration.semanticNormalThreshold &&
                suffixSemanticLowRatio >= config.wrongSuffixSemanticLowRatio &&
                calibration.identityReliable &&
                suffixIdentityMedian < calibration.identityLowThreshold &&
                suffixIdentityLowRatio >= config.wrongSuffixIdentityLowRatio &&
                (!future.trusted || futureIdentitySupport < calibration.futureIdentityThreshold)
            val suffixTailOwnedByBook = if (suffixAbsolutelyLow || baseSuffixDualStrongLow || fragmentTail) {
                val sufCast = if (castProfile.reliable) {
                    suffixCastCache.getOrPut(offset) { castProfile.match(text.substring(offset)) }
                } else {
                    null
                }
                val sufWorld = worldFingerprint.tailSliceScore(text, offset)
                val guard = evaluateV5TailProtection(
                    text = text,
                    offset = offset,
                    foreignLeadScore = sufCast?.foreignLeadScore ?: 0.0,
                    wholeForeignLeadScore = wholeForeignLeadScore,
                    wholeSalientRatio = wholeSalientRatio,
                    wholeCastOwnScore = wholeCastOwnScore,
                    castProfile = castProfile,
                    sufWorld = sufWorld,
                    hasTailSceneBreak = hasTailSceneBreak,
                    titleKeywords = titleKeywords
                )
                val latePostscriptInCandidate = !fragmentSoup.confirmed &&
                    !fragmentSoup.suspect &&
                    !fragmentTail &&
                    text.length >= 1600 &&
                    offset * 100 >= text.length * 72 &&
                    (text.length - offset) <= 650 &&
                    wholeCastOwnScore >= 6.0 &&
                    (sufCast?.foreignLeadScore ?: 0.0) < 4.5
                val zeroForeignFlashbackInCandidate = !fragmentSoup.confirmed &&
                    !fragmentSoup.suspect &&
                    !fragmentTail &&
                    castProfile.reliable &&
                    wholeCastOwnScore >= 3.5 &&
                    wholeForeignLeadScore == 0.0 &&
                    (sufCast?.foreignLeadScore ?: 0.0) == 0.0 &&
                    sufWorld.foreignWorldAllScore < 2.5 &&
                    text.length >= 1600 &&
                    offset >= 256
                guard.protected || latePostscriptInCandidate || zeroForeignFlashbackInCandidate
            } else {
                false
            }
            val checkCastSplit = castProfile.reliable &&
                text.length - offset >= config.castSpliceMinSuffixChars &&
                !futureRescue &&
                (
                    !rawSuffixSafe ||
                        (
                            config.safeSuffixLowRatio == 0.0 &&
                                calibration.semanticMedian >= config.minDualWrongSemanticMedian &&
                                calibration.identityReliable &&
                                suffixIdentityLowRatio >= 0.45
                            )
                    ) &&
                (suffixSemanticLowRatio >= 0.25 || suffixIdentityLowRatio >= 0.40 || fragmentTail)
            val castSpliceSplit = if (checkCastSplit) {
                if (castProfile.hasAnyOwnMember(text, offset)) {
                    false
                } else {
                    val prefixMatch = prefixCastCache.getOrPut(offset) {
                        castProfile.match(text.substring(0, offset))
                    }
                    if (prefixMatch.protagonistHits + prefixMatch.supportingHits >= 1) {
                        val suffixFullMatch = suffixCastCache.getOrPut(offset) {
                            castProfile.match(text.substring(offset))
                        }
                        val lateNonForeignPostscript = !fragmentSoup.confirmed &&
                            !fragmentSoup.suspect &&
                            !fragmentTail &&
                            suffixFullMatch.foreignLeadScore == 0.0 &&
                            offset * 100 >= text.length * 72 &&
                            text.length - offset <= 650
                        !lateNonForeignPostscript && suffixFullMatch.ownScore == 0.0 && (
                            (suffixFullMatch.foreignLeadScore >= config.castSpliceForeignLead &&
                                (suffixSemanticLowRatio >= 0.25 || suffixIdentityLowRatio >= 0.40)) ||
                                (suffixSemanticLowRatio >= 0.45 && suffixIdentityLowRatio >= 0.45)
                            )
                    } else {
                        false
                    }
                }
            } else {
                false
            }
            val suffixSafe = (rawSuffixSafe && !castSpliceSplit) || suffixTailOwnedByBook
            val suffixDualStrongLow = baseSuffixDualStrongLow ||
                (castSpliceSplit && (!future.trusted || futureIdentitySupport < calibration.futureIdentityThreshold))
            val dualStrongWrong = calibration.semanticMedian >= config.minDualWrongSemanticMedian && (
                suffixDualStrongLow ||
                    (suffixAbsolutelyLow && (!calibration.identityReliable || suffixIdentityLowRatio >= config.wrongSuffixIdentityLowRatio)) ||
                    (fragmentTail &&
                        suffixSemanticMedian < calibration.semanticNormalThreshold &&
                        (!calibration.identityReliable ||
                            (suffixIdentityMedian < calibration.identityLowThreshold &&
                                suffixIdentityLowRatio >= config.wrongSuffixIdentityLowRatio)) &&
                        (!future.trusted || futureIdentitySupport < calibration.futureIdentityThreshold))
                )
            val needsPrefixSemantic = !futureRescue && !tailRisk && !suffixSafe && (
                suffixAbsolutelyLow ||
                    suffixDualStrongLow ||
                    fragmentTail ||
                    (
                        offset <= config.maxFragmentOffset &&
                            (
                                (suffixLowRatio >= config.suspectSuffixLowRatio &&
                                    longestLowRun >= config.suspectLongestLowRun) ||
                                    (localRupture >= config.suspectLocalRupture &&
                                        suffixRepeatRatio <= config.suspectFragmentRepeatRatio)
                                )
                        )
                )
            val (prefixSupport, prefixIdentity) = if (needsPrefixSemantic) {
                val bucketOffset = ((offset / 64).coerceAtLeast(1) * 64).coerceAtMost(offset)
                bucketPrefixCache.getOrPut(bucketOffset) {
                    val bucketPrefix = text.substring(0, bucketOffset)
                    support.membership(bucketPrefix) to support.identity(bucketPrefix)
                }
            } else {
                val priorWindows = currentWindows.filter { window -> window.end <= offset }
                if (priorWindows.isNotEmpty()) {
                    priorWindows.map { window -> window.support }.median() to
                        priorWindows.map { window -> window.identity }.median()
                } else {
                    0.0 to 0.0
                }
            }
            val belongDrop = prefixSupport - suffixMedian
            val identityDrop = prefixIdentity - suffixIdentities.median()
            val prefixBelongs = prefixSupport >= calibration.prefixThreshold || castSpliceSplit
            val fragmentPrefixBelongs = fragmentTail &&
                offset >= config.minFragmentPrefixChars &&
                prefixSupport >= calibration.lowThreshold * config.fragmentPrefixThresholdRatio

            val score = candidateScore(
                prefixSupport = prefixSupport,
                suffixMedian = suffixMedian,
                suffixLowRatio = suffixLowRatio,
                longestLowRun = longestLowRun,
                suffixIdentityLowRatio = suffixIdentityLowRatio,
                localRupture = localRupture,
                suffixRepeatRatio = suffixRepeatRatio,
                futureRescue = futureRescue,
                tailRisk = tailRisk,
                calibration = calibration,
                offset = offset
            )

            V8Candidate(
                offset = offset,
                score = score,
                prefixSupport = prefixSupport,
                prefixIdentity = prefixIdentity,
                suffixSupportMedian = suffixMedian,
                suffixSemanticMedian = suffixSemanticMedian,
                suffixIdentityMedian = suffixIdentityMedian,
                suffixLowRatio = suffixLowRatio,
                suffixSemanticLowRatio = suffixSemanticLowRatio,
                longestLowRun = longestLowRun,
                suffixIdentityLowRatio = suffixIdentityLowRatio,
                localRupture = localRupture,
                suffixRepeatRatio = suffixRepeatRatio,
                belongDrop = belongDrop,
                identityDrop = identityDrop,
                futureTrusted = future.trusted,
                futureSupport = futureSupport,
                futureIdentitySupport = futureIdentitySupport,
                futureFragmentRisk = future.fragmentRisk,
                futureRescue = futureRescue,
                tailRisk = tailRisk,
                suffixSafe = suffixSafe,
                prefixBelongs = prefixBelongs,
                fragmentPrefixBelongs = fragmentPrefixBelongs,
                suffixAbsolutelyLow = suffixAbsolutelyLow,
                suffixDualStrongLow = suffixDualStrongLow,
                dualStrongWrong = dualStrongWrong,
                fragmentTail = fragmentTail,
                lowThreshold = calibration.lowThreshold,
                normalThreshold = calibration.normalThreshold,
                semanticLowThreshold = calibration.semanticLowThreshold,
                identityLowThreshold = calibration.identityLowThreshold,
                referenceMedian = calibration.median
            )
        }
    }

    private fun decide(
        candidates: List<V8Candidate>,
        whole: V8WholeChapter,
        midSplice: V8MidSpliceEvalInput?,
        midEval: V8MidSpliceEvalResult,
        fragmentSoup: V8FragmentSoupResult
    ): V8Decision {
        val wrong = candidates
            .filter { candidate ->
                (candidate.prefixBelongs || candidate.fragmentPrefixBelongs) &&
                    (candidate.suffixAbsolutelyLow || candidate.suffixDualStrongLow || candidate.fragmentTail) &&
                    !candidate.futureRescue &&
                    !candidate.tailRisk &&
                    !candidate.suffixSafe
            }
            .maxByOrNull { candidate -> candidate.score }
        if (fragmentSoup.confirmed) {
            if (wrong != null) {
                return V8Decision(
                    status = V8PsbmtStatus.WRONG_CONFIRMED,
                    type = V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT,
                    offset = wrong.offset,
                    confidence = maxOf(wrong.score, 0.90),
                    evidence = wrong.toEvidence() +
                        whole.toEvidence("whole") +
                        fragmentSoupEvidence(fragmentSoup) +
                        mapOf("dualStrongWrong" to true)
                )
            }
            val splitOffset = fragmentSoup.splitOffset?.takeIf { it > 0 }
            return V8Decision(
                status = V8PsbmtStatus.WRONG_CONFIRMED,
                type = if (splitOffset != null) V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT else V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT,
                offset = splitOffset,
                confidence = if (fragmentSoup.hardBreak) 0.94 else 0.90,
                evidence = fragmentSoupEvidence(fragmentSoup) +
                    whole.toEvidence("whole") +
                    mapOf("dualStrongWrong" to true)
            )
        }
        if (wrong != null) {
            return V8Decision(
                status = V8PsbmtStatus.WRONG_CONFIRMED,
                type = V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT,
                offset = wrong.offset,
                confidence = if (wrong.dualStrongWrong) max(wrong.score, 0.72) else wrong.score,
                evidence = wrong.toEvidence() +
                    whole.toEvidence("whole") +
                    mapOf("dualStrongWrong" to wrong.dualStrongWrong)
            )
        }

        if (midSplice != null && midEval.confirmed) {
            val confidence = maxOf(0.78, midEval.fusionProb, (midSplice.prefixRatio - midSplice.suffixRatio).coerceIn(0.65, 0.96))
            return V8Decision(
                status = V8PsbmtStatus.WRONG_CONFIRMED,
                type = V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT,
                offset = midSplice.offset,
                confidence = confidence,
                evidence = midSpliceEvidence(midSplice, midEval) +
                    whole.toEvidence("whole") +
                    mapOf("dualStrongWrong" to true)
            )
        }

        val tailRisk = candidates.maxByOrNull { candidate -> if (candidate.tailRisk) candidate.score else -1.0 }
        if ((tailRisk?.tailRisk == true || whole.tailRisk) && !whole.dualStrongWrong) {
            val tailEvidence = tailRisk?.toEvidence() ?: emptyMap()
            return V8Decision(
                status = V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED,
                type = V8PsbmtType.POSSIBLE_TAIL_CLUSTER,
                offset = tailRisk?.offset,
                confidence = max(tailRisk?.score ?: 0.0, whole.score),
                evidence = tailEvidence + whole.toEvidence("whole")
            )
        }

        if (whole.dualStrongWrong) {
            return V8Decision(
                status = V8PsbmtStatus.WRONG_CONFIRMED,
                type = V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT,
                offset = null,
                confidence = max(whole.score, 0.72),
                evidence = whole.toEvidence("whole") + mapOf("dualStrongWrong" to true)
            )
        }

        if (midSplice != null && midEval.suspect) {
            return V8Decision(
                status = V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED,
                type = V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT,
                offset = midSplice.offset,
                confidence = midEval.fusionProb,
                evidence = midSpliceEvidence(midSplice, midEval) + whole.toEvidence("whole")
            )
        }

        val suspect = candidates
            .filter { candidate ->
                !candidate.suffixSafe &&
                    !candidate.futureRescue &&
                    candidate.prefixBelongs &&
                    candidate.offset <= config.maxFragmentOffset &&
                    ((candidate.suffixLowRatio >= config.suspectSuffixLowRatio &&
                        candidate.longestLowRun >= config.suspectLongestLowRun) ||
                        (candidate.localRupture >= config.suspectLocalRupture &&
                            candidate.suffixRepeatRatio <= config.suspectFragmentRepeatRatio))
            }
            .maxByOrNull { candidate -> candidate.score }
        if (suspect != null) {
            return V8Decision(
                status = V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED,
                type = V8PsbmtType.PREFIX_SUFFIX_FOREIGN_TEXT,
                offset = suspect.offset,
                confidence = suspect.score,
                evidence = suspect.toEvidence() + whole.toEvidence("whole")
            )
        }

        if (whole.suspectWrong) {
            return V8Decision(
                status = V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED,
                type = V8PsbmtType.WHOLE_CHAPTER_FOREIGN_TEXT,
                offset = null,
                confidence = whole.score,
                evidence = whole.toEvidence("whole") +
                    if (fragmentSoup.suspect) fragmentSoupEvidence(fragmentSoup) else emptyMap()
            )
        }

        if (fragmentSoup.suspect) {
            val splitOffset = fragmentSoup.splitOffset?.takeIf { it > 0 }
            return V8Decision(
                status = V8PsbmtStatus.SUSPECT_RECHECK_REQUIRED,
                type = V8PsbmtType.POSSIBLE_TAIL_CLUSTER,
                offset = splitOffset,
                confidence = 0.62,
                evidence = fragmentSoupEvidence(fragmentSoup) + whole.toEvidence("whole")
            )
        }

        val best = candidates.maxByOrNull { candidate -> candidate.score }
        return V8Decision(
            status = V8PsbmtStatus.NORMAL,
            type = V8PsbmtType.NONE,
            offset = best?.offset,
            confidence = 1.0 - (best?.score ?: 0.0),
            evidence = (best?.toEvidence() ?: emptyMap()) +
                whole.toEvidence("whole") +
                mapOf(
                    "fragmentSoup" to false,
                    "fragmentSoupSuspect" to false,
                    "soupRepeatRatio" to fragmentSoup.tailRepeatRatio
                )
        )
    }

    private fun fragmentSoupEvidence(soup: V8FragmentSoupResult): Map<String, Any?> {
        return mapOf(
            "fragmentSoup" to soup.confirmed,
            "fragmentSoupSuspect" to soup.suspect,
            "soupMode" to soup.reasonSummary,
            "soupHardBreak" to soup.hardBreak,
            "soupHardBreakOffset" to soup.hardBreakOffset,
            "soupRepeatRatio" to soup.tailRepeatRatio,
            "soupAdjJumpRatio" to soup.adjJumpRatio,
            "soupForeignNames" to soup.distinctForeignNames,
            "soupSingletonRatio" to soup.singletonNameRatio,
            "soupCliffRatio" to soup.lengthCliffRatio,
            "soupIntraDrop" to soup.intraWindowRefDrop
        )
    }

    private fun isFutureRescue(
        future: V8FutureEvidence,
        futureSupport: Double,
        futureIdentitySupport: Double,
        calibration: V8Calibration
    ): Boolean {
        if (!future.trusted) return false
        val effectiveThreshold = max(config.futureRescueThreshold, calibration.semanticNormalThreshold)
        val identityAligned = !calibration.identityReliable ||
            futureIdentitySupport >= calibration.futureIdentityThreshold
        val semanticAlignedRescue = futureSupport >= effectiveThreshold && identityAligned
        val strongIdentityRescue = calibration.identityReliable &&
            futureIdentitySupport >= calibration.futureIdentityStrongThreshold &&
            futureSupport >= calibration.semanticLowThreshold
        return semanticAlignedRescue || strongIdentityRescue
    }

    private fun candidateScore(
        prefixSupport: Double,
        suffixMedian: Double,
        suffixLowRatio: Double,
        longestLowRun: Int,
        suffixIdentityLowRatio: Double,
        localRupture: Double,
        suffixRepeatRatio: Double,
        futureRescue: Boolean,
        tailRisk: Boolean,
        calibration: V8Calibration,
        offset: Int
    ): Double {
        val prefixNorm = (prefixSupport / calibration.normalThreshold.coerceAtLeast(0.001)).coerceIn(0.0, 1.0)
        val suffixWeak = ((calibration.lowThreshold - suffixMedian) / calibration.lowThreshold.coerceAtLeast(0.001))
            .coerceIn(0.0, 1.0)
        val lowRunNorm = (longestLowRun.toDouble() / config.wrongLongestLowRun).coerceIn(0.0, 1.0)
        val fragmentNorm = ((config.suspectFragmentRepeatRatio - suffixRepeatRatio) / config.suspectFragmentRepeatRatio)
            .coerceIn(0.0, 1.0)
        return (
            0.30 * suffixLowRatio +
                0.25 * suffixWeak +
                0.18 * lowRunNorm +
                0.12 * prefixNorm +
                0.08 * suffixIdentityLowRatio +
                0.10 * localRupture +
                0.14 * fragmentNorm +
                positionBonus(offset) +
                (if (tailRisk) 0.10 else 0.0) -
                (if (futureRescue) 0.35 else 0.0)
            ).coerceIn(0.0, 1.0)
    }

    private fun midSpliceEvidence(
        midSplice: V8MidSpliceEvalInput,
        eval: V8MidSpliceEvalResult
    ): Map<String, Any?> {
        return mapOf(
            "offset" to midSplice.offset,
            "midSpliceOffset" to midSplice.offset,
            "midSplicePrefixRatio" to midSplice.prefixRatio,
            "midSpliceSuffixRatio" to midSplice.suffixRatio,
            "midSpliceSuffixRawCos" to midSplice.suffixRawCosine,
            "midSpliceSelfCos" to midSplice.selfCosine,
            "midSpliceSpatialCast" to midSplice.spatialCastTakeover,
            "midSpliceEmbeddedHeading" to midSplice.embeddedHeading,
            "midSpliceSalientGate" to midSplice.salientOrTripleGate,
            "midSpliceForeignLead" to midSplice.foreignLeadName,
            "midSpliceForeignLeadScore" to midSplice.foreignLeadScore,
            "midSplicePersonFlip" to midSplice.suffixPersonFlip,
            "midFusionProb" to eval.fusionProb,
            "midFusionLogit" to eval.fusionLogit,
            "midTailProtected" to eval.tailProtected,
            "midTailProtectReason" to eval.tailProtectReason,
            "midWorldOwn" to eval.sufWorldOwn,
            "midWorldForeignAll" to eval.sufWorldForeignAll
        )
    }

    private fun wholeChapter(
        currentText: String,
        windows: List<V8Window>,
        futureLazy: Lazy<V8FutureEvidence>,
        calibration: V8Calibration,
        support: V8Support,
        castProfile: V8BookCastProfile,
        currentCast: V8CastChapterMatch?,
        refNarration: V8NarrationStyle,
        bigramProfile: V8BigramProfile,
        salientProfile: V8SalientNgramProfile,
        wholeSalient: V8SalientScore,
        worldFingerprint: V8WorldFingerprint,
        wholeWorld: V8WorldMatch,
        futureTexts: List<String>,
        narrationPersonFlip: Boolean,
        midSplicePresent: Boolean,
        midSpliceConfirmed: Boolean,
        hasTailSceneBreak: Boolean,
        titleKeywords: List<String>,
        fragmentSoup: V8FragmentSoupResult,
        onNeedFuture: () -> Unit = {}
    ): V8WholeChapter {
        val wholeBigramCosLazy = lazy(LazyThreadSafetyMode.NONE) {
            if (bigramProfile.reliable) bigramProfile.cosine(currentText) else 0.0
        }
        val wholeBigramRatioLazy = lazy(LazyThreadSafetyMode.NONE) {
            if (bigramProfile.reliable) bigramProfile.relativeRatio(currentText) else 0.0
        }
        if (windows.isEmpty()) {
            return V8WholeChapter(
                score = 0.0,
                supportMedian = 0.0,
                lowRatio = 0.0,
                semanticMedian = 0.0,
                semanticLowRatio = 0.0,
                identityMedian = 0.0,
                identityLowRatio = 0.0,
                futureIdentitySupport = 0.0,
                futureRescue = false,
                tailRisk = false,
                dualStrongWrong = false,
                suspectWrong = false,
                castReliable = castProfile.reliable,
                castOwnScore = currentCast?.ownScore ?: 0.0,
                castProtagHits = currentCast?.protagonistHits ?: 0,
                castSupportHits = currentCast?.supportingHits ?: 0,
                castForeignLeadScore = currentCast?.foreignLeadScore ?: 0.0,
                castForeignLeadName = currentCast?.foreignLeadName,
                castSharedForeignFuture = false,
                narrationPersonFlip = narrationPersonFlip,
                wholeBigramCos = wholeBigramCosLazy.value,
                wholeBigramRatio = wholeBigramRatioLazy.value,
                wholeSalientCos = wholeSalient.rawCos,
                wholeSalientRatio = wholeSalient.ratio,
                wholeWorldOwn = wholeWorld.ownWorldScore,
                wholeWorldForeignAll = wholeWorld.foreignWorldAllScore
            )
        }
        val supports = windows.map { window -> window.support }
        val semantics = windows.map { window -> window.semantic }
        val identities = windows.map { window -> window.identity }
        val median = supports.median()
        val semanticMedian = semantics.median()
        val identityMedian = identities.median()
        val lowRatio = supports.count { value -> value < calibration.lowThreshold }.toDouble() / supports.size
        val semanticLowRatio = semantics.count { value -> value < calibration.semanticLowThreshold }.toDouble() / semantics.size
        val identityLowRatio = identities.count { value -> value < calibration.identityLowThreshold }.toDouble() / identities.size
        val futureWindows = windows.take(config.maxSuffixWindows)
        val wholeDivergesFromRefs = lowRatio >= config.tailClusterLowRatio ||
            (semanticLowRatio >= config.tailClusterLowRatio &&
                (!calibration.identityReliable || identityLowRatio >= config.tailClusterIdentityLowRatio))
        val wholeFutureSignal = wholeDivergesFromRefs ||
            lowRatio >= config.wholeChapterWrongLowRatio ||
            semanticLowRatio >= config.wholeSuspectSemanticLowRatio ||
            (castProfile.reliable && currentCast != null && (
                (currentCast.ownScore == 0.0 && currentCast.foreignLeadName != null) ||
                    currentCast.foreignLeadScore >= config.castWholeStrongForeignLead
                )) ||
            narrationPersonFlip ||
            fragmentSoup.confirmed ||
            fragmentSoup.suspect ||
            midSpliceConfirmed ||
            (salientProfile.reliable && wholeSalient.ratio < 0.65)
        if (wholeFutureSignal) {
            onNeedFuture()
        }
        val wholeNeedsFuture = futureTexts.isNotEmpty() && (
            wholeFutureSignal ||
                (castProfile.reliable && (currentCast == null || currentCast.ownScore < config.castProtectMinOwnScore))
            )
        val future = if (wholeNeedsFuture) futureLazy.value else V8FutureEvidence.Unavailable
        val futureSupport = future.suffixSupport(futureWindows, support)
        val futureIdentitySupport = future.suffixIdentitySupport(futureWindows)
        val futureRescue = isFutureRescue(future, futureSupport, futureIdentitySupport, calibration)
        val futureCloserThanRefs = futureSupport > semanticMedian + config.tailClusterSemanticGain ||
            (calibration.identityReliable &&
                futureIdentitySupport >= calibration.futureIdentityThreshold &&
                identityMedian < calibration.identityLowThreshold)
        val baseTailRisk = !future.trusted &&
            future.available &&
            futureSupport >= config.tailClusterFutureThreshold &&
            futureCloserThanRefs &&
            wholeDivergesFromRefs
        val baseDualStrongWrong = !futureRescue &&
            calibration.semanticMedian >= config.minDualWrongSemanticMedian &&
            ((semanticLowRatio >= config.wholeDualWrongSemanticLowRatio && semanticMedian < calibration.semanticNormalThreshold) ||
                lowRatio >= config.wholeChapterWrongLowRatio) &&
            calibration.identityReliable &&
            identityLowRatio >= config.wholeDualWrongIdentityLowRatio &&
            identityMedian < calibration.identityLowThreshold &&
            (!future.trusted || futureIdentitySupport < calibration.futureIdentityThreshold)
        val baseSuspectWrong = !futureRescue && (
            lowRatio >= config.wholeChapterWrongLowRatio ||
                (semanticLowRatio >= config.wholeSuspectSemanticLowRatio &&
                    (!calibration.identityReliable || identityLowRatio >= config.wholeSuspectIdentityLowRatio))
            )

        val bodyTailText = if (castProfile.reliable) {
            castProfile.tailSliceForOwnershipCheck(currentText)
        } else if (currentText.length > 550) {
            currentText.substring(350)
        } else {
            currentText
        }
        val bodyTailCast = if (castProfile.reliable) castProfile.match(bodyTailText) else null
        val bodyTailWorld = worldFingerprint.match(bodyTailText)
        val bodyProtectedOwnCast = !midSpliceConfirmed &&
            castProfile.reliable &&
            currentCast != null &&
            bodyTailCast != null &&
            currentCast.protagonistHits >= 1 &&
            bodyTailCast.protagonistHits >= 1 &&
            currentCast.ownScore >= config.castProtectMinOwnScore &&
            bodyTailCast.ownScore >= config.castProtectMinBodyOwnScore
        val futureOwnMax = if (castProfile.reliable) {
            futureTexts.maxOfOrNull { text -> castProfile.match(text).ownScore } ?: 0.0
        } else {
            0.0
        }
        val foreignLeadName = currentCast?.foreignLeadName
        val sharedForeignLeadWithFuture = castProfile.reliable &&
            currentCast != null &&
            currentCast.ownScore == 0.0 &&
            foreignLeadName != null &&
            futureOwnMax == 0.0 &&
            futureTexts.any { text -> text.contains(foreignLeadName) }
        val castTailRisk = sharedForeignLeadWithFuture && !futureRescue

        // V5 Guarded Dominant Foreign-Lead Override
        val dominantForeignOverride = currentCast != null &&
            currentCast.protagonistHits == 0 &&
            currentCast.ownScore <= 3.0 &&
            wholeWorld.ownWorldScore == 0.0 &&
            wholeSalient.ratio < 0.75 &&
            currentCast.foreignLeadScore >= maxOf(7.0, currentCast.ownScore * 4.0)
        val effectiveOwnZero = currentCast != null &&
            (currentCast.ownScore == 0.0 || dominantForeignOverride)

        val effectiveRatio = if (salientProfile.reliable) wholeSalient.ratio else wholeBigramRatioLazy.value
        val effectiveCos = if (salientProfile.reliable) wholeSalient.rawCos else wholeBigramCosLazy.value
        val castDualWrong = castProfile.reliable &&
            currentCast != null &&
            effectiveOwnZero &&
            !futureRescue &&
            calibration.semanticMedian >= config.minDualWrongSemanticMedian &&
            castProfile.referenceHitRatio >= config.castWholeMinRefHitRatio && (
                (sharedForeignLeadWithFuture &&
                    currentCast.foreignLeadScore >= config.castWholeStrongForeignLead &&
                    (semanticLowRatio >= 0.22 ||
                        semanticMedian < calibration.semanticNormalThreshold ||
                        ((salientProfile.reliable || bigramProfile.reliable) && effectiveRatio <= 0.45) ||
                        narrationPersonFlip)) ||
                    (currentCast.foreignLeadScore >= config.castWholeVeryStrongForeignLead &&
                        (semanticLowRatio >= 0.25 ||
                            (semanticMedian < calibration.semanticNormalThreshold &&
                                (!(salientProfile.reliable || bigramProfile.reliable) || effectiveRatio < 0.55)) ||
                            narrationPersonFlip)) ||
                    (currentCast.foreignLeadScore >= config.castWholeStrongForeignLead &&
                        ((semanticMedian < calibration.semanticNormalThreshold && identityLowRatio >= 0.40) ||
                            semanticLowRatio >= 0.35 ||
                            narrationPersonFlip ||
                            ((salientProfile.reliable || bigramProfile.reliable) && effectiveRatio <= 0.40))) ||
                    (currentCast.foreignLeadScore >= 6.1 &&
                        (salientProfile.reliable || bigramProfile.reliable) &&
                        effectiveCos <= 0.22 &&
                        effectiveRatio <= 0.57)
                )
        val castSuspect = castProfile.reliable &&
            currentCast != null &&
            effectiveOwnZero &&
            !futureRescue &&
            castProfile.referenceHitRatio >= config.castWholeZeroMinRefHitRatio && (
                (semanticLowRatio >= 0.35 && identityLowRatio >= 0.45) ||
                    (currentCast.foreignLeadScore >= config.castWholeStrongForeignLead &&
                        (semanticLowRatio >= 0.20 || identityLowRatio >= 0.35)) ||
                    narrationPersonFlip
                )
        val nonConstantSemantic = calibration.semanticMedian < 0.999 || semanticLowRatio > 0.0
        val currentOwnZero = !castProfile.reliable || effectiveOwnZero
        val bigramDualWrong = nonConstantSemantic &&
            bigramProfile.reliable &&
            calibration.semanticMedian >= config.minDualWrongSemanticMedian &&
            config.safeSuffixLowRatio == 0.0 &&
            !futureRescue && (
                (currentOwnZero &&
                    wholeBigramCosLazy.value <= config.wholeBigramStrongMaxCos &&
                    wholeBigramRatioLazy.value <= config.wholeBigramStrongMaxRatio &&
                    (castProfile.reliable ||
                        semanticLowRatio >= 0.15 ||
                        semanticMedian < calibration.semanticNormalThreshold)) ||
                    (castProfile.reliable &&
                        effectiveOwnZero &&
                        wholeBigramCosLazy.value <= config.wholeBigramZeroCastMaxCos &&
                        wholeBigramRatioLazy.value <= config.wholeBigramZeroCastMaxRatio &&
                        (semanticLowRatio >= 0.25 ||
                            semanticMedian < calibration.semanticNormalThreshold ||
                            (currentCast?.foreignLeadScore ?: 0.0) >= 2.5 ||
                            narrationPersonFlip)) ||
                    (castProfile.reliable &&
                        effectiveOwnZero &&
                        wholeBigramCosLazy.value <= 0.24 &&
                        wholeBigramRatioLazy.value <= 0.40 &&
                        lowRatio >= 0.25)
                )

        // V5 Calibrated Multi-Signal Whole Fusion (8b when BGE dense >= 0.70, 6b fallback otherwise)
        val castOwnLog = if (castProfile.reliable && currentCast != null) ln(1.0 + currentCast.ownScore) else 0.0
        val castFl = if (castProfile.reliable && currentCast != null) currentCast.foreignLeadScore else 0.0
        val castZeroRel = if (castProfile.reliable && currentCast != null && currentCast.ownScore == 0.0) 1.0 else 0.0
        val prefixOnlyProtagSuspicion = currentText.length >= 900 &&
            castProfile.reliable &&
            !castProfile.hasBodyOwnCast(currentText) &&
            (fragmentSoup.confirmed || fragmentSoup.suspect || wholeSalient.ratio < 0.35)
        val castProtagAny = when {
            !castProfile.reliable || currentCast == null -> 0.0
            prefixOnlyProtagSuspicion -> if ((bodyTailCast?.protagonistHits ?: 0) >= 1) 1.0 else 0.0
            currentCast.protagonistHits >= 1 -> 1.0
            else -> 0.0
        }
        val salRaw = wholeSalient.rawCos.coerceIn(0.0, 1.0)
        val salRat = wholeSalient.ratio.coerceIn(0.0, 3.0)
        val w1Own = ln(1.0 + wholeWorld.ownWorldScore)
        val w1Fall = wholeWorld.foreignWorldAllScore
        val bgeDelta = semanticMedian - calibration.semanticMedian
        val bgeZ = (bgeDelta / maxOf(1.4826 * calibration.semanticMad, 0.01)).coerceIn(-12.0, 6.0)
        val isFirstPerson = refNarration.reliable && refNarration.firstPersonRatio >= FIRST_PERSON_MODE_THRESHOLD
        val useFullBge = calibration.semanticMedian >= BGE_DENSE_MIN_MEDIAN

        val fusionLogit = when {
            useFullBge ->
                16.541 -
                    0.548 * castOwnLog +
                    0.097 * castFl +
                    1.837 * castZeroRel -
                    2.495 * castProtagAny -
                    9.088 * salRaw -
                    3.238 * salRat -
                    0.884 * w1Own +
                    0.059 * w1Fall -
                    15.045 * semanticMedian -
                    9.331 * bgeDelta +
                    0.187 * bgeZ +
                    2.927 * semanticLowRatio
            isFirstPerson ->
                3.982 -
                    1.092 * castOwnLog +
                    0.221 * castFl +
                    1.078 * castZeroRel -
                    0.204 * castProtagAny -
                    11.609 * salRaw -
                    2.448 * salRat -
                    0.847 * w1Own +
                    0.083 * w1Fall
            else ->
                4.323 -
                    0.616 * castOwnLog +
                    0.093 * castFl +
                    1.771 * castZeroRel -
                    2.286 * castProtagAny -
                    9.377 * salRaw -
                    3.896 * salRat -
                    0.904 * w1Own +
                    0.068 * w1Fall
        }
        val fusionProb = sigmoid(fusionLogit)
        val fusionStrongThr = when {
            useFullBge && isFirstPerson -> WHOLE_1STP_STRONG_THRESHOLD_8B
            useFullBge -> WHOLE_STRONG_THRESHOLD_8B
            isFirstPerson -> WHOLE_1STP_STRONG_THRESHOLD_6B
            else -> WHOLE_STRONG_THRESHOLD_6B
        }
        val fusionSuspectThr = when {
            useFullBge && isFirstPerson -> WHOLE_1STP_SUSPECT_THRESHOLD_8B
            useFullBge -> WHOLE_SUSPECT_THRESHOLD_8B
            isFirstPerson -> WHOLE_1STP_SUSPECT_THRESHOLD_6B
            else -> WHOLE_SUSPECT_THRESHOLD_6B
        }
        val fusionEligible = nonConstantSemantic &&
            config.safeSuffixLowRatio == 0.0 &&
            calibration.semanticMedian >= config.minDualWrongSemanticMedian &&
            !futureRescue &&
            (salientProfile.reliable || castProfile.reliable)
        val rawFusionStrongWrong = fusionEligible && fusionProb >= fusionStrongThr
        val downgradeCleanFusionStrong = rawFusionStrongWrong &&
            fusionProb < 0.975 &&
            (currentCast?.foreignLeadScore ?: 0.0) == 0.0 &&
            semanticLowRatio < 0.12 &&
            (!calibration.identityReliable || identityLowRatio < 0.25) &&
            wholeSalient.rawCos >= 0.14
        val fusionStrongWrong = rawFusionStrongWrong && !downgradeCleanFusionStrong
        val fusionSuspectWrong = fusionEligible &&
            !fusionStrongWrong &&
            (downgradeCleanFusionStrong || fusionProb >= fusionSuspectThr)

        val salientProtected = !midSplicePresent &&
            salientProfile.reliable &&
            wholeSalient.rawCos >= 0.28 &&
            wholeSalient.ratio >= 0.65 &&
            (!castProfile.reliable || (currentCast?.ownScore ?: 0.0) > 0.0 || wholeWorld.ownWorldScore >= 2.5) &&
            !baseDualStrongWrong &&
            (currentCast?.foreignLeadScore ?: 0.0) < config.castWholeStrongForeignLead
        val bigramProtected = !salientProfile.reliable &&
            bigramProfile.reliable &&
            !midSplicePresent &&
            wholeBigramCosLazy.value >= config.wholeBigramProtectMinCos &&
            wholeBigramRatioLazy.value >= config.wholeBigramProtectMinRatio &&
            (!castProfile.reliable || (currentCast?.ownScore ?: 0.0) > 0.0) &&
            !baseDualStrongWrong &&
            (currentCast?.foreignLeadScore ?: 0.0) < config.castWholeStrongForeignLead
        val tailWorldProtected = !midSpliceConfirmed &&
            (currentCast?.foreignLeadScore ?: 0.0) == 0.0 &&
            bodyTailWorld.ownWorldScore >= 3.5 &&
            bodyTailWorld.foreignWorldAllScore < 3.5 &&
            wholeSalient.ratio >= 0.45
        val sceneBreakProtected = !midSpliceConfirmed &&
            hasTailSceneBreak &&
            (currentCast?.foreignLeadScore ?: 0.0) == 0.0 &&
            (wholeSalient.ratio >= 0.60 || (currentCast?.ownScore ?: 0.0) >= 8.0)
        val titleTailProtected = !midSpliceConfirmed &&
            (currentCast?.foreignLeadScore ?: 0.0) == 0.0 &&
            bodyTailWorld.foreignWorldAllScore < 3.5 &&
            matchesTitleKeywordsInTail(bodyTailText, titleKeywords) &&
            wholeSalient.ratio >= 0.35

        val zeroForeignFlashbackWholeProtected = !midSpliceConfirmed &&
            !fragmentSoup.confirmed &&
            !fragmentSoup.suspect &&
            !fusionStrongWrong &&
            castProfile.reliable &&
            currentCast != null &&
            currentCast.protagonistHits >= 1 &&
            currentCast.ownScore >= 6.0 &&
            currentCast.foreignLeadScore == 0.0 &&
            wholeWorld.foreignWorldAllScore < 2.5 &&
            bodyTailWorld.foreignWorldAllScore < 2.5 &&
            (!salientProfile.reliable || wholeSalient.ratio >= 0.45) &&
            lowRatio <= 0.78 &&
            semanticLowRatio <= 0.78

        val protectedOwn = bodyProtectedOwnCast ||
            salientProtected ||
            bigramProtected ||
            tailWorldProtected ||
            sceneBreakProtected ||
            titleTailProtected ||
            zeroForeignFlashbackWholeProtected
        val tailRisk = !protectedOwn && (baseTailRisk || castTailRisk)
        val dualStrongWrong = !protectedOwn && (baseDualStrongWrong || castDualWrong || bigramDualWrong || fusionStrongWrong)
        val suspectWrong = !protectedOwn && (baseSuspectWrong || castSuspect || fusionSuspectWrong)

        val weak = max(
            ((calibration.lowThreshold - median) / calibration.lowThreshold.coerceAtLeast(0.001)).coerceIn(0.0, 1.0),
            ((calibration.semanticLowThreshold - semanticMedian) / calibration.semanticLowThreshold.coerceAtLeast(0.001)).coerceIn(0.0, 1.0)
        )
        val baseScore = 0.55 * max(lowRatio, semanticLowRatio) +
            0.25 * weak +
            0.15 * (if (calibration.identityReliable) identityLowRatio else 0.0) +
            (if (tailRisk) 0.10 else 0.0) +
            (if (castDualWrong || bigramDualWrong || fusionStrongWrong) 0.12 else 0.0) -
            (if (futureRescue) 0.35 else 0.0) -
            (if (protectedOwn) 0.25 else 0.0)
        val finalScore = if (dualStrongWrong) maxOf(baseScore, fusionProb, 0.72) else maxOf(baseScore, if (suspectWrong) fusionProb else 0.0)
        return V8WholeChapter(
            score = finalScore.coerceIn(0.0, 1.0),
            supportMedian = median,
            lowRatio = lowRatio,
            semanticMedian = semanticMedian,
            semanticLowRatio = semanticLowRatio,
            identityMedian = identityMedian,
            identityLowRatio = identityLowRatio,
            futureIdentitySupport = futureIdentitySupport,
            futureRescue = futureRescue,
            tailRisk = tailRisk,
            dualStrongWrong = dualStrongWrong,
            suspectWrong = suspectWrong,
            castReliable = castProfile.reliable,
            castOwnScore = currentCast?.ownScore ?: 0.0,
            castProtagHits = currentCast?.protagonistHits ?: 0,
            castSupportHits = currentCast?.supportingHits ?: 0,
            castForeignLeadScore = currentCast?.foreignLeadScore ?: 0.0,
            castForeignLeadName = foreignLeadName,
            castSharedForeignFuture = sharedForeignLeadWithFuture,
            narrationPersonFlip = narrationPersonFlip,
            wholeBigramCos = if (!salientProfile.reliable || wholeBigramCosLazy.isInitialized()) wholeBigramCosLazy.value else 0.0,
            wholeBigramRatio = if (!salientProfile.reliable || wholeBigramRatioLazy.isInitialized()) wholeBigramRatioLazy.value else 0.0,
            wholeSalientCos = wholeSalient.rawCos,
            wholeSalientRatio = wholeSalient.ratio,
            wholeWorldOwn = wholeWorld.ownWorldScore,
            wholeWorldForeignAll = wholeWorld.foreignWorldAllScore,
            wholeFusionProb = fusionProb,
            wholeFusionLogit = fusionLogit,
            dominantForeignOverride = dominantForeignOverride
        )
    }

    private fun buildFutureEvidence(
        futureTexts: List<String>,
        futureCleanEntries: List<Pair<V8ChapterContext, V8CleanText>>,
        support: V8Support,
        calibration: V8Calibration,
        castProfile: V8BookCastProfile,
        worldFingerprint: V8WorldFingerprint,
        refNarration: V8NarrationStyle,
        peerMedianLength: Int?
    ): V8FutureEvidence {
        val text = futureTexts.joinToString("")
        if (text.length < config.minFutureChapterChars) return V8FutureEvidence.Unavailable
        val clipped = text.take(config.maxFutureCharsForTrust)
        val rawWindows = indexedWindows(clipped)
        if (rawWindows.isEmpty()) return V8FutureEvidence.Unavailable
        if (semanticModel is V8BgeSemanticModel) {
            semanticModel.prefetch(rawWindows.map { window -> window.text }.distinct())
        }
        val windows = rawWindows.map { window ->
            window.withSupport(
                support = support.membership(window.text),
                identity = support.identity(window.text),
                semantic = support.semantic(window.text)
            )
        }
        val trust = windows.map { window -> window.support }.median()
        val trustIdentity = windows.map { window -> window.identity }.median()
        val fragmentRisk = hasEarlyFragmentRisk(text)
        val baseTrusted = trust >= calibration.futureTrustThreshold &&
            (!calibration.identityReliable || trustIdentity >= calibration.identityLowThreshold)
        val futureSoupResults = futureCleanEntries.map { (ctx, clean) ->
            V8FragmentCoherenceAnalyzer.analyze(
                chapterTitle = ctx.title,
                cleanedBody = clean.body,
                keptLines = clean.keptLines,
                keptLineOffsets = clean.keptLineOffsets,
                castProfile = castProfile,
                worldFingerprint = worldFingerprint,
                peerMedianLength = peerMedianLength
            )
        }
        val futureSoupCorrupted = futureSoupResults.any { it.confirmed } &&
            futureCleanEntries.indices.all { idx ->
                val cleanBody = futureCleanEntries[idx].second.body
                futureSoupResults[idx].confirmed ||
                    futureSoupResults[idx].suspect ||
                    (castProfile.reliable && (cleanBody.length >= 800 && !castProfile.hasBodyOwnCast(cleanBody)))
            }
        val futureCastCorrupted = baseTrusted &&
            castProfile.reliable &&
            castProfile.referenceHitRatio >= config.castWholeMinRefHitRatio &&
            run {
                val matches = futureTexts.map { ft -> castProfile.match(ft) }
                val hasGenuineOwnHit = futureCleanEntries.indices.any { idx ->
                    val cleanBody = futureCleanEntries[idx].second.body
                    val m = matches[idx]
                    val soup = futureSoupResults[idx]
                    !soup.confirmed &&
                        !soup.suspect &&
                        (m.ownScore >= 4.0 ||
                            (m.ownScore > 0.0 && (cleanBody.length < 800 || castProfile.hasBodyOwnCast(cleanBody))))
                }
                if (hasGenuineOwnHit) return@run false
                if (futureSoupResults.any { it.confirmed }) return@run true
                val futureWorldMatches = futureTexts.map { ft -> worldFingerprint.match(ft) }
                // Require at least 2 distinct own-book world terms so a single shared source footer/watermark
                // (e.g. parenthetical boilerplate ending in "号") or coincidental term cannot shield a zero-cast corrupted tail.
                if (futureWorldMatches.any { wm -> wm.ownWorldHits >= 2 && wm.ownWorldScore >= 2.0 }) return@run false
                val futureNarration = V8NarrationStyle.analyze(futureTexts.joinToString("\n"))
                val personFlip = V8NarrationStyle.isPersonFlip(refNarration, futureNarration) ||
                    (refNarration.reliable && futureNarration.reliable &&
                        ((refNarration.firstPersonRatio < 0.10 && futureNarration.firstPersonRatio >= FIRST_PERSON_MODE_THRESHOLD) ||
                            (refNarration.firstPersonRatio >= 0.65 && futureNarration.firstPersonRatio <= 0.10)))
                if (personFlip) return@run true
                val isFirstPersonRef = refNarration.reliable && refNarration.firstPersonRatio >= FIRST_PERSON_MODE_THRESHOLD
                val isFirstPersonFutureCompatible = refNarration.reliable &&
                    futureNarration.reliable &&
                    refNarration.firstPersonRatio >= MIXED_FIRST_PERSON_REF_MIN_RATIO &&
                    futureNarration.firstPersonRatio >= FIRST_PERSON_MODE_THRESHOLD
                if (!isFirstPersonRef && !isFirstPersonFutureCompatible) {
                    matches.any { m -> m.foreignLeadScore >= config.castWholeStrongForeignLead }
                } else {
                    // In 1st-person or 1st-person-framed prequel prose where "我" is unnamed, a single new arc companion
                    // without substantial foreign world terminology is normal; require both very strong foreign lead
                    // and foreign world terminology to disqualify future rescue.
                    futureTexts.indices.any { idx ->
                        matches[idx].foreignLeadScore >= config.castWholeVeryStrongForeignLead &&
                            futureWorldMatches[idx].foreignWorldAllScore >= 3.0
                    }
                }
            }
        return V8FutureEvidence.Available(
            windows = windows,
            vectors = support.vectors(text.take(config.maxFutureCharsForTrust)),
            sketch = support.sketch(text.take(config.maxFutureCharsForTrust)),
            trust = trust,
            fragmentRisk = fragmentRisk,
            trusted = baseTrusted && !futureCastCorrupted && !futureSoupCorrupted
        )
    }

    private fun hasEarlyFragmentRisk(text: String): Boolean {
        return candidateOffsets(text).any { offset ->
            if (offset > config.maxFragmentOffset || offset >= text.length) return@any false
            val suffixText = text.substring(offset, min(text.length, offset + config.maxFragmentChars))
            suffixText.length >= config.minFragmentChars &&
                v8RepeatedNgramRatio(suffixText) <= config.fragmentRepeatRatio &&
                localRupture(text, offset) >= config.fragmentLocalRupture
        }
    }

    private fun calibrateReference(support: V8Support, referenceWindows: List<String>): V8Calibration {
        val values = ArrayList<Double>(referenceWindows.size)
        val semanticValues = ArrayList<Double>(referenceWindows.size)
        val identityValues = ArrayList<Double>(referenceWindows.size)
        referenceWindows.forEachIndexed { index, window ->
            val mem = support.referenceMembership(window, index)
            if (mem > 0.0) values.add(mem)
            val sem = support.referenceSemantic(window, index)
            if (sem > 0.0) semanticValues.add(sem)
            identityValues.add(support.referenceIdentity(window, index))
        }
        val median = values.median()
        val mad = values.map { value -> abs(value - median) }.median()
        val lowThreshold = (median - max(config.lowThresholdMinDrop, config.lowThresholdMadMultiplier * mad))
            .coerceIn(config.minLowThreshold, config.maxLowThreshold)
        val normalThreshold = (median - max(config.normalThresholdMinDrop, config.normalThresholdMadMultiplier * mad))
            .coerceAtLeast(lowThreshold + config.minNormalThresholdGap)
            .coerceAtMost(config.maxNormalThreshold)

        val semanticMedian = semanticValues.median()
        val semanticMad = semanticValues.map { value -> abs(value - semanticMedian) }.median()
        val semanticLowThreshold = (semanticMedian - max(config.semanticLowMinDrop, config.semanticLowMadMultiplier * semanticMad))
            .coerceAtLeast(0.0)
        val semanticNormalThreshold = (semanticMedian - max(config.semanticNormalMinDrop, config.semanticNormalMadMultiplier * semanticMad))
            .coerceAtLeast(semanticLowThreshold)

        val identityMedian = identityValues.median()
        val identityMad = identityValues.map { value -> abs(value - identityMedian) }.median()
        val identityReliable = identityMedian >= config.minReliableIdentityMedian
        val identityLowThreshold = if (identityReliable) {
            min(config.identityLowThreshold, max(identityMedian * config.identityLowThresholdRatio, 0.0015))
        } else {
            config.identityLowThreshold
        }
        val futureIdentityThreshold = if (identityReliable) {
            min(config.tailClusterFutureIdentityThreshold, max(config.futureIdentityMinThreshold, identityLowThreshold * config.futureIdentityRatio))
        } else {
            config.tailClusterFutureIdentityThreshold
        }
        val futureIdentityStrongThreshold = min(
            config.tailClusterFutureIdentityThreshold,
            futureIdentityThreshold * config.futureIdentityStrongMultiplier
        )

        return V8Calibration(
            median = median,
            mad = mad,
            lowThreshold = lowThreshold,
            normalThreshold = normalThreshold,
            prefixThreshold = (normalThreshold * config.prefixThresholdRatio).coerceAtLeast(lowThreshold),
            futureTrustThreshold = (normalThreshold * config.futureTrustThresholdRatio).coerceAtLeast(lowThreshold),
            semanticMedian = semanticMedian,
            semanticMad = semanticMad,
            semanticLowThreshold = semanticLowThreshold,
            semanticNormalThreshold = semanticNormalThreshold,
            identityMedian = identityMedian,
            identityMad = identityMad,
            identityLowThreshold = identityLowThreshold,
            identityReliable = identityReliable,
            futureIdentityThreshold = futureIdentityThreshold,
            futureIdentityStrongThreshold = futureIdentityStrongThreshold
        )
    }

    private fun candidateOffsets(text: String): List<Int> {
        val end = min(
            config.maxSparseCandidateOffset,
            max(config.minCandidateOffset, (text.length * config.maxCandidateRatio).toInt())
        )
        val offsets = LinkedHashSet<Int>()
        var dense = config.minCandidateOffset
        while (dense <= min(config.maxDenseCandidateOffset, end)) {
            offsets.add(dense)
            dense += config.denseCandidateStride
        }
        var sparse = config.firstSparseCandidateOffset
        while (sparse <= end) {
            offsets.add(sparse)
            sparse += config.sparseCandidateStride
        }
        return offsets.toList()
    }

    internal fun semanticWindowTexts(cleanedBody: String): List<String> {
        return boundedSemanticWindows(cleanedBody).map { window -> window.text }
    }

    private fun boundedSemanticWindows(text: String): List<V8Window> {
        val all = indexedWindows(text)
        val maxWindows = config.maxCurrentSemanticWindows
        if (maxWindows <= 0 || all.size <= maxWindows) return all
        val tailCount = config.currentSemanticTailWindows.coerceIn(0, maxWindows - 1)
        val headCount = maxWindows - tailCount
        return ArrayList<V8Window>(maxWindows).apply {
            addAll(all.take(headCount))
            if (tailCount > 0) addAll(all.takeLast(tailCount))
        }
    }

    private fun indexedWindows(text: String): List<V8Window> {
        val compactText = compact(text)
        if (compactText.length < config.minWindowChars) return emptyList()
        if (compactText.length <= config.windowSize) return listOf(V8Window(0, compactText.length, compactText))
        val windows = ArrayList<V8Window>()
        var start = 0
        while (start + config.minWindowChars <= compactText.length) {
            val end = min(compactText.length, start + config.windowSize)
            windows.add(V8Window(start, end, compactText.substring(start, end)))
            if (end >= compactText.length) break
            start += config.windowStride
        }
        return windows
    }

    private fun localRupture(text: String, offset: Int): Double {
        val left = compact(text.substring(max(0, offset - config.localRuptureChars), offset))
        val right = compact(text.substring(offset, min(text.length, offset + config.localRuptureChars)))
        if (left.length < config.minWindowChars || right.length < config.minWindowChars) return 0.0
        return (1.0 - cosine(v8CharVector(left), v8CharVector(right))).coerceIn(0.0, 1.0)
    }

    private fun clean(raw: String, chapterTitle: String): V8CleanText {
        val cacheKey = if (cleanCacheEnabled) cleanCacheKey(raw, chapterTitle) else null
        if (cacheKey != null) {
            synchronized(cleanCache) {
                cleanCache[cacheKey]?.let { cached -> return cached }
            }
        }
        val normalized = raw
            .replace(HTML_BR_TAG, "\n")
            .replace(HTML_P_CLOSE_TAG, "\n")
            .replace(HTML_ANY_TAG, "")
            .replace('\u00a0', ' ')
            .replace("&nbsp;", " ")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
        val kept = ArrayList<String>()
        val keptOffsets = ArrayList<Int>()
        var currentBodyLength = 0
        var removedChars = 0
        normalized.lines()
            .map { line -> line.trim() }
            .filter { line -> line.isNotBlank() }
            .forEachIndexed { index, line ->
                val remove = (index == 0 && chapterTitle.isNotBlank() && titleKey(line) == titleKey(chapterTitle)) ||
                    isShellLine(line) ||
                    kept.lastOrNull() == line
                if (remove) {
                    removedChars += line.length
                } else {
                    keptOffsets.add(currentBodyLength)
                    kept.add(line)
                    currentBodyLength += line.length
                }
            }
        val rawEmbeddedHeadingOffsets = if (kept.size >= 4) {
            val currentOrdinal = if (chapterTitle.isNotBlank() && kept.any { line -> line.startsWith('第') }) {
                EMBEDDED_HEADING_NORMALIZER.normalize(chapterTitle).ordinal
            } else {
                null
            }
            kept.indices
                .filter { idx -> idx in 2 until kept.lastIndex }
                .mapNotNull { idx ->
                    val offset = keptOffsets[idx]
                    val remaining = currentBodyLength - offset
                    if (offset >= 200 && remaining >= 300 &&
                        V8BookCastProfile.isEmbeddedChapterHeadingLine(kept[idx], currentOrdinal)
                    ) {
                        offset
                    } else {
                        null
                    }
                }
        } else {
            emptyList()
        }
        val minExplicitNoteOffset = maxOf(400, (currentBodyLength * 35) / 100)
        val minLooseNoteOffset = maxOf(400, (currentBodyLength * 55) / 100)
        val explicitNoteIdx = kept.indices.firstOrNull { idx ->
            val offset = keptOffsets[idx]
            rawEmbeddedHeadingOffsets.none { headingOffset -> headingOffset > offset } &&
                (
                    (offset >= minExplicitNoteOffset && TRAILING_AUTHOR_NOTE_REGEX.matches(kept[idx])) ||
                        (offset >= minLooseNoteOffset &&
                            idx > 0 &&
                            TRAILING_SEPARATOR_REGEX.matches(kept[idx - 1]) &&
                            (TRAILING_SEPARATOR_AUTHOR_NOTE_REGEX.matches(kept[idx]) ||
                                TRAILING_PS_NOTE_REGEX.matches(kept[idx])))
                    )
        }
        val unheaderedNoteIdx = if (explicitNoteIdx == null && currentBodyLength >= 600) {
            val minUnheaderedOffset = maxOf(400, (currentBodyLength * 50) / 100)
            (1 until kept.size).firstOrNull { idx ->
                val offset = keptOffsets[idx]
                val tailChars = currentBodyLength - offset
                offset >= minUnheaderedOffset &&
                    tailChars <= (currentBodyLength * 45) / 100 &&
                    rawEmbeddedHeadingOffsets.none { headingOffset -> headingOffset >= offset } &&
                    UNHEADERED_AUTHOR_START_REGEX.containsMatchIn(kept[idx]) &&
                    run {
                        val tailText = kept.subList(idx, kept.size).joinToString("")
                        AUTHOR_META_KEYWORDS.any { keyword -> tailText.contains(keyword) }
                    }
            }
        } else {
            null
        }
        val noteIdx = explicitNoteIdx ?: unheaderedNoteIdx
        var cutIdx = kept.size
        if (noteIdx != null) {
            cutIdx = noteIdx
            while (cutIdx > 0 && TRAILING_SEPARATOR_REGEX.matches(kept[cutIdx - 1])) {
                cutIdx -= 1
            }
        }
        val finalKept = if (cutIdx < kept.size) kept.subList(0, cutIdx) else kept
        val cutOffset = if (cutIdx < keptOffsets.size) keptOffsets[cutIdx] else currentBodyLength
        val embeddedHeadingOffsets = rawEmbeddedHeadingOffsets.filter { offset -> offset < cutOffset }
        val sceneBreakOffsets = finalKept.indices.mapNotNull { idx ->
            if (SCENE_BREAK_LINE_REGEX.matches(finalKept[idx])) keptOffsets[idx] else null
        }
        val body = finalKept.joinToString("").trim()
        val noiseDenominator = (body.length + removedChars).coerceAtLeast(1)
        return V8CleanText(
            body = body,
            removedChars = removedChars,
            noiseRatio = removedChars.toDouble() / noiseDenominator,
            embeddedHeadingOffsets = embeddedHeadingOffsets,
            sceneBreakOffsets = sceneBreakOffsets,
            keptLines = finalKept.toList(),
            keptLineOffsets = if (finalKept.isEmpty()) emptyList() else keptOffsets.subList(0, finalKept.size).toList()
        ).also { result ->
            if (cacheKey != null) {
                synchronized(cleanCache) {
                    cleanCache[cacheKey] = result
                }
            }
        }
    }

    private fun evaluateV5TailProtection(
        text: String,
        offset: Int,
        foreignLeadScore: Double,
        wholeForeignLeadScore: Double,
        wholeSalientRatio: Double,
        wholeCastOwnScore: Double,
        castProfile: V8BookCastProfile,
        sufWorld: V8WorldMatch,
        hasTailSceneBreak: Boolean,
        titleKeywords: List<String>
    ): V8TailProtectResult {
        val safeOffset = offset.coerceIn(0, text.length)
        val remainder = text.substring(safeOffset)
        if (castProfile.reliable && remainder.isNotEmpty()) {
            val sufCast = castProfile.match(remainder)
            val tailSlice = remainder.takeLast(maxOf(400, (remainder.length * 40) / 100).coerceAtMost(remainder.length))
            val tailCast = if (tailSlice.length < remainder.length) castProfile.match(tailSlice) else sufCast
            if (sufCast.protagonistHits >= 1 ||
                tailCast.protagonistHits >= 1 ||
                (sufCast.ownScore >= 6.0 && sufCast.foreignLeadScore == 0.0) ||
                (tailCast.ownScore >= 6.0 && tailCast.foreignLeadScore == 0.0) ||
                (sufCast.associatedHits >= 1 &&
                    tailCast.associatedHits >= 1 &&
                    sufCast.ownScore >= 2.0 &&
                    tailCast.foreignLeadScore == 0.0 &&
                    (sufCast.foreignLeadScore == 0.0 ||
                        (tailCast.ownScore >= 1.24 && sufCast.foreignLeadScore < 4.5)))
            ) {
                return V8TailProtectResult(true, "cast_tail")
            }
        }
        if (foreignLeadScore == 0.0 && wholeForeignLeadScore == 0.0 &&
            sufWorld.ownWorldScore >= 3.5 && sufWorld.foreignWorldAllScore < 3.5
        ) {
            return V8TailProtectResult(true, "world_tail")
        }
        if (hasTailSceneBreak && foreignLeadScore == 0.0 && wholeForeignLeadScore == 0.0 &&
            (wholeSalientRatio >= 0.60 || wholeCastOwnScore >= 8.0)
        ) {
            return V8TailProtectResult(true, "scene_break_epilogue")
        }
        if (foreignLeadScore == 0.0 && wholeForeignLeadScore == 0.0 &&
            sufWorld.foreignWorldAllScore < 3.5 &&
            matchesTitleKeywordsInTail(remainder, titleKeywords)
        ) {
            return V8TailProtectResult(true, "title_suffix_anchor")
        }
        return V8TailProtectResult(false, null)
    }

    private fun hasTailSceneBreak(sceneBreakOffsets: List<Int>, bodyLength: Int): Boolean {
        if (sceneBreakOffsets.isEmpty() || bodyLength <= 0) return false
        return sceneBreakOffsets.any { offset ->
            offset >= (bodyLength * 70) / 100 && (bodyLength - offset) <= (bodyLength * 30) / 100
        }
    }

    private fun extractTitleKeywords(title: String): List<String> {
        if (title.isBlank()) return emptyList()
        var cleaned = TITLE_NOISE_REGEX.replace(title.trim(), " ")
        cleaned = TITLE_PREFIX_STRIP_REGEX.replace(cleaned, "").trim()
        if (cleaned.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        TITLE_PUNCT_SPLIT_REGEX.split(cleaned).forEach { rawPart ->
            val part = rawPart.trim()
            if (part.length < 2 || part in TITLE_STOP_FRAGMENTS || part in TITLE_GENERIC_WORDS || part in V8BookCastProfile.V5_STOP_WORDS) {
                return@forEach
            }
            if (part.all { it.isDigit() }) return@forEach
            out.add(part)
            if (part.length >= 5) {
                TITLE_SUB_SPLIT_REGEX.split(part).forEach { rawSub ->
                    val sub = rawSub.trim()
                    if (sub.length in 2..6 &&
                        sub !in TITLE_STOP_FRAGMENTS &&
                        sub !in TITLE_GENERIC_WORDS &&
                        sub !in V8BookCastProfile.V5_STOP_WORDS
                    ) {
                        out.add(sub)
                    }
                }
            }
        }
        return out.toList()
    }

    private fun matchesTitleKeywordsInTail(tail: String, keywords: List<String>): Boolean {
        if (tail.isEmpty() || keywords.isEmpty()) return false
        return keywords.any { kw ->
            if (kw.length >= 3) {
                tail.contains(kw)
            } else {
                countKeywordOccurrences(tail, kw) >= 1
            }
        }
    }

    private fun countKeywordOccurrences(text: String, needle: String): Int {
        if (needle.isEmpty() || text.length < needle.length) return 0
        var count = 0
        var from = 0
        while (true) {
            val found = text.indexOf(needle, from)
            if (found < 0) break
            count += 1
            from = found + needle.length
        }
        return count
    }

    private fun <T> selectEvenlySpacedItems(items: List<T>, maxCount: Int): List<T> {
        if (maxCount <= 0) return emptyList()
        if (items.size <= maxCount) return items
        if (maxCount == 1) return listOf(items.first())
        val last = items.size - 1
        return (0 until maxCount).map { idx ->
            items[((last.toLong() * idx) / (maxCount - 1)).toInt()]
        }
    }

    private fun sigmoid(z: Double): Double {
        val clamped = z.coerceIn(-30.0, 30.0)
        return 1.0 / (1.0 + exp(-clamped))
    }

    private fun cleanCacheKey(raw: String, chapterTitle: String): String {
        val digest = MessageDigest.getInstance("MD5")
        fun update(value: String) {
            digest.update(value.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        update(chapterTitle)
        update(raw.length.toString())
        update(raw)
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun isShellLine(line: String): Boolean {
        if (line.length > config.maxShellLineChars) return false
        return shellPatterns.any { pattern -> pattern.containsMatchIn(line) }
    }

    private fun titleKey(value: String): String {
        return value.replace(TITLE_KEY_SEPARATOR, "").lowercase()
    }

    private fun isDialogueContinuationSplit(text: String, offset: Int): Boolean {
        if (offset <= 0 || offset >= text.length) return false
        val prevChar = text[offset - 1]
        val nextChar = text[offset]
        if (prevChar in DIALOGUE_OPEN_BOUNDARY_CHARS || nextChar in DIALOGUE_CLOSE_BOUNDARY_CHARS) {
            return true
        }
        val windowStart = max(0, offset - DIALOGUE_QUOTE_SCAN_CHARS)
        val recentPrefix = text.substring(windowStart, offset)
        val openDoubleCn = recentPrefix.count { it == '“' } - recentPrefix.count { it == '”' }
        val openCorner = recentPrefix.count { it == '「' } - recentPrefix.count { it == '」' }
        val openDoubleCorner = recentPrefix.count { it == '『' } - recentPrefix.count { it == '』' }
        return openDoubleCn > 0 || openCorner > 0 || openDoubleCorner > 0
    }

    private fun positionBonus(offset: Int): Double {
        return when (offset) {
            in 128..148 -> 0.04
            in 86..105 -> 0.03
            in 158..190 -> 0.02
            else -> 0.0
        }
    }

    private fun terminal(
        status: V8PsbmtStatus,
        type: V8PsbmtType,
        current: V8CleanText,
        startedAtMs: Long
    ): V8PsbmtResult {
        return V8PsbmtResult(
            status = status,
            type = type,
            offset = null,
            confidence = 0.0,
            cleanedLength = current.body.length,
            removedChars = current.removedChars,
            noiseRatio = current.noiseRatio,
            ms = System.currentTimeMillis() - startedAtMs,
            evidence = emptyMap(),
            candidates = emptyList()
        )
    }

    private val shellPatterns = listOf(
        Regex("""(?i)(https?://|www\.|\.com|\.net|\.org|最新网址|最新地址|网址)"""),
        Regex("""(请收藏|加入书签|收藏本站|方便下次阅读)"""),
        Regex("""(上一章|下一章|返回目录|点击下一页|本章未完)"""),
        Regex("""(手机用户|手机版|客户端|APP|app下载|微信公众号)"""),
        Regex("""(推荐票|月票|求票|投票)"""),
        Regex("""^\s*[a-zA-Z_$][\w$]*\([^)]{0,80}\);\s*$""")
    )

    companion object {
        private val HTML_BR_TAG = Regex("""(?i)<\s*br\s*/?\s*>""")
        private val HTML_P_CLOSE_TAG = Regex("""(?i)</\s*p\s*>""")
        private val HTML_ANY_TAG = STRICT_HTML_TAG_REGEX
        private val TITLE_KEY_SEPARATOR = Regex("""[\s\p{Punct}，。！？、；：“”‘’（）【】《》]+""")
        private const val DIALOGUE_QUOTE_SCAN_CHARS = 120
        private val DIALOGUE_OPEN_BOUNDARY_CHARS = setOf('“', '「', '『', '：')
        private val DIALOGUE_CLOSE_BOUNDARY_CHARS = setOf('”', '」', '』')
        private val EMBEDDED_HEADING_NORMALIZER = ChapterNormalizer()
        private val TRAILING_SEPARATOR_REGEX = Regex("""^[-—–=*~·＿_\s]{3,}$""")
        private val TRAILING_AUTHOR_NOTE_REGEX = Regex(
            """^(?:[-—–=*~·＿_\s]{0,20})(?:作者有话要说|作者的话|作者寄语|作者题外话|题外话|小剧场)(?:\s*[：:].*|\s*)$"""
        )
        private val TRAILING_SEPARATOR_AUTHOR_NOTE_REGEX = Regex("""^作者说(?:\s*[：:].*|\s*)$""")
        private val TRAILING_PS_NOTE_REGEX = Regex("""^(?:P\.?S\.?|附言)\s*[：:].*$""", RegexOption.IGNORE_CASE)
        private val UNHEADERED_AUTHOR_START_REGEX = Regex(
            """^(?:看到有些书友|看到书友|有书友问|关于.*?的设定|这里简要介绍|简要介绍一下|作者菌|作者君|宅猪这里|顺便说一下|顺便提一下|感谢.*?打赏|感谢.*?月票|求一下月票|求个推荐票|求月票|求订阅|求收藏|今天.*?两更|今天.*?三更|明天.*?加更|卡文了|写到这里|(?:P\.?S|PS)[：:.\s])"""
        )
        private val AUTHOR_META_KEYWORDS = listOf(
            "书友", "读者", "月票", "推荐票", "打赏", "订阅", "收藏", "加更", "两更", "三更",
            "码字", "卡文", "作者", "写书", "本书", "简介", "龙套", "书评", "键盘", "学问", "求票"
        )
        private val SCENE_BREAK_LINE_REGEX = Regex(
            """^(?:[※＊*★☆◆◇■□●○\-—–=_~·＿]{3,}|[※＊*\-—]{2,}.*[※＊*\-—]{2,})$"""
        )
        private val TITLE_PREFIX_STRIP_REGEX = Regex(
            """^(?:卷[一二三四五六七八九十百千万\d]+\s+[^第\s]+\s+)?(?:第?\s*[0-9０-９零〇一二两三四五六七八九十百千万]+\s*[章节回话卷]\s*|[0-9０-９]+\s*[.、]\s*|[零〇一二两三四五六七八九十百千万]+\s+)"""
        )
        private val TITLE_NOISE_REGEX = Regex("""[（(][^）)]*(?:更|求|票|上|下|中|一|二|三|\d+)[^）)]*[）)]""")
        private val TITLE_PUNCT_SPLIT_REGEX = Regex("""[\s，。！？、；：“”‘’（）()【】《》—\-·.?!:：]+""")
        private val TITLE_SUB_SPLIT_REGEX = Regex("""[的了是在有和与我你他她这那]+""")
        private val TITLE_STOP_FRAGMENTS = setOf(
            "上", "下", "中", "前", "后", "第", "章", "节", "回", "卷", "正文", "大结局", "番外", "楔子", "引子", "尾声"
        )
        private val TITLE_GENERIC_WORDS = setOf(
            "自己", "没有", "一个", "不是", "什么", "怎么", "这个", "那个", "他们", "我们",
            "开始", "结束", "之后", "之前", "现在", "原来", "其实", "就是", "还是", "或者",
            "如果", "虽然", "但是", "因为", "所以", "天下", "世界", "人间", "故事", "消息",
            "秘密", "真相", "变化", "问题", "办法", "机会", "选择", "决定", "离开", "回来",
            "出现", "消失", "归来", "重逢", "相遇", "再见", "今天", "明天", "昨天", "最后",
            "第一", "第二", "第三", "一次", "一天", "一夜", "一生", "一切", "所有",
            "加更", "求票", "月票", "推荐", "上架", "感言", "完本", "番外", "尾声"
        )

        private const val BGE_DENSE_MIN_MEDIAN = 0.70
        private const val MIXED_FIRST_PERSON_REF_MIN_RATIO = 0.15
        private const val FIRST_PERSON_MODE_THRESHOLD = 0.35
        private const val WHOLE_STRONG_THRESHOLD_8B = 0.920
        private const val WHOLE_SUSPECT_THRESHOLD_8B = 0.780
        private const val WHOLE_1STP_STRONG_THRESHOLD_8B = 0.960
        private const val WHOLE_1STP_SUSPECT_THRESHOLD_8B = 0.860
        private const val WHOLE_STRONG_THRESHOLD_6B = 0.940
        private const val WHOLE_SUSPECT_THRESHOLD_6B = 0.820
        private const val WHOLE_1STP_STRONG_THRESHOLD_6B = 0.960
        private const val WHOLE_1STP_SUSPECT_THRESHOLD_6B = 0.880
        private const val MID_FUSION_STRONG_THRESHOLD_8B = 0.900
        private const val MID_FUSION_SUSPECT_THRESHOLD_8B = 0.780
        private const val MID_FUSION_STRONG_THRESHOLD_6B = 0.910
        private const val MID_FUSION_SUSPECT_THRESHOLD_6B = 0.800
        private const val FAST_PATH_MIN_CURRENT_CHARS = 600
        private const val FAST_PATH_CLIFF_OVERRIDE_MIN_CHARS = 1_800

        internal fun isStrongSameBookPovSuffix(
            prefixRatio: Double,
            suffixRatio: Double,
            suffixRawCosine: Double,
            selfCosine: Double,
            wholeCastOwnScore: Double,
            foreignLeadScore: Double,
            suffixPersonFlip: Boolean,
            embeddedHeading: Boolean,
            postSemLowRatio: Double
        ): Boolean = suffixRatio >= 0.85 &&
            suffixRawCosine >= 0.22 &&
            (prefixRatio - suffixRatio) <= 0.15 &&
            selfCosine >= 0.11 &&
            wholeCastOwnScore >= 8.0 &&
            foreignLeadScore < 6.0 &&
            !suffixPersonFlip &&
            !embeddedHeading &&
            postSemLowRatio < 0.40
    }
}

data class V8PsbmtConfig(
    val minCurrentChars: Int = 300,
    val minReferenceChapterChars: Int = 300,
    val minFutureChapterChars: Int = 220,
    val minReferenceChapters: Int = 2,
    val maxReferenceChapters: Int = 5,
    val maxFutureChapters: Int = 1,
    val maxReferenceCharsPerChapter: Int = 2_600,
    val minReferenceWindows: Int = 6,
    val maxNoiseRatio: Double = 0.50,
    val maxShellLineChars: Int = 96,
    val windowSize: Int = 192,
    val windowStride: Int = 192,
    val minWindowChars: Int = 64,
    val semanticMinGram: Int = 2,
    val semanticMaxGram: Int = 4,
    val identityMinGram: Int = 3,
    val identityMaxGram: Int = 6,
    val minIdentityWeight: Double = 1.0,
    val semanticWeight: Double = 0.68,
    val identityWeight: Double = 0.32,
    val minIdentitySketchTerms: Int = 80,
    val minCandidateOffset: Int = 64,
    val maxDenseCandidateOffset: Int = 260,
    val firstSparseCandidateOffset: Int = 284,
    val maxSparseCandidateOffset: Int = 800,
    val maxCandidateRatio: Double = 0.55,
    val denseCandidateStride: Int = 8,
    val sparseCandidateStride: Int = 24,
    val minSuffixChars: Int = 220,
    val maxSuffixChars: Int = 960,
    val maxSuffixWindows: Int = 10,
    val minPostWindowOverlap: Int = 80,
    val minFragmentChars: Int = 500,
    val maxFragmentChars: Int = 3_200,
    val maxFutureCharsForTrust: Int = 3_200,
    val minLowThreshold: Double = 0.35,
    val maxLowThreshold: Double = 0.72,
    val lowThresholdMinDrop: Double = 0.015,
    val lowThresholdMadMultiplier: Double = 1.8,
    val normalThresholdMinDrop: Double = 0.007,
    val normalThresholdMadMultiplier: Double = 1.0,
    val minNormalThresholdGap: Double = 0.006,
    val maxNormalThreshold: Double = 0.86,
    val prefixThresholdRatio: Double = 0.82,
    val futureTrustThresholdRatio: Double = 0.92,
    val safeSuffixLowRatio: Double = 0.0,
    val identityLowThreshold: Double = 0.08,
    val wrongSuffixLowRatio: Double = 0.70,
    val wrongLongestLowRun: Int = 3,
    val suspectSuffixLowRatio: Double = 0.50,
    val suspectLongestLowRun: Int = 2,
    val futureRescueThreshold: Double = 0.55,
    val tailClusterFutureThreshold: Double = 0.86,
    val tailClusterFutureIdentityThreshold: Double = 0.08,
    val tailClusterLowRatio: Double = 0.45,
    val tailClusterIdentityLowRatio: Double = 0.80,
    val localRuptureChars: Int = 192,
    val suspectLocalRupture: Double = 0.86,
    val fragmentLocalRupture: Double = 0.86,
    val fragmentRepeatRatio: Double = 0.125,
    val suspectFragmentRepeatRatio: Double = 0.11,
    val maxFragmentOffset: Int = 320,
    val minFragmentPrefixChars: Int = 48,
    val fragmentPrefixThresholdRatio: Double = 0.55,
    val wholeChapterWrongLowRatio: Double = 0.70,
    val maxReturnedCandidates: Int = 12,
    val semanticLowMinDrop: Double = 0.008,
    val semanticLowMadMultiplier: Double = 1.1,
    val semanticNormalMinDrop: Double = 0.004,
    val semanticNormalMadMultiplier: Double = 0.7,
    val minReliableIdentityMedian: Double = 0.004,
    val identityLowThresholdRatio: Double = 0.40,
    val futureIdentityMinThreshold: Double = 0.004,
    val futureIdentityRatio: Double = 0.65,
    val futureIdentityStrongMultiplier: Double = 1.8,
    val wholeDualWrongSemanticLowRatio: Double = 0.45,
    val wholeDualWrongIdentityLowRatio: Double = 0.55,
    val wholeSuspectSemanticLowRatio: Double = 0.40,
    val wholeSuspectIdentityLowRatio: Double = 0.55,
    val wrongSuffixSemanticLowRatio: Double = 0.50,
    val wrongSuffixIdentityLowRatio: Double = 0.65,
    val fragmentCorroborationLowRatio: Double = 0.30,
    val fragmentCorroborationIdentityLowRatio: Double = 0.55,
    val tailClusterSemanticGain: Double = 0.008,
    val minDualWrongSemanticMedian: Double = 0.45,
    val castWholeStrongForeignLead: Double = 3.5,
    val castWholeVeryStrongForeignLead: Double = 5.5,
    val castWholeMinRefHitRatio: Double = 0.70,
    val castWholeZeroMinRefHitRatio: Double = 0.75,
    val castSpliceMinSuffixChars: Int = 360,
    val castSpliceForeignLead: Double = 3.0,
    val castProtectMinOwnScore: Double = 3.0,
    val castProtectMinBodyOwnScore: Double = 2.0,
    val wholeBigramStrongMaxCos: Double = 0.170,
    val wholeBigramStrongMaxRatio: Double = 0.36,
    val wholeBigramZeroCastMaxCos: Double = 0.195,
    val wholeBigramZeroCastMaxRatio: Double = 0.44,
    val wholeBigramProtectMinCos: Double = 0.32,
    val wholeBigramProtectMinRatio: Double = 0.65,
    val maxCurrentSemanticWindows: Int = 18,
    val currentSemanticTailWindows: Int = 3
)

data class V8PsbmtInput(
    val previousChapters: List<V8ChapterContext>,
    val current: V8ChapterContext,
    val nextChapters: List<V8ChapterContext> = emptyList(),
    val castProfileOverride: V8BookCastProfile? = null,
    val bigramProfileOverride: V8BigramProfile? = null,
    val salientProfileOverride: V8SalientNgramProfile? = null,
    val worldFingerprintOverride: V8WorldFingerprint? = null,
    val narrationStyleOverride: V8NarrationStyle? = null,
    val allReferenceTexts: List<String> = emptyList(),
    val peerMedianLength: Int? = null
)

data class V8ChapterContext(
    val index: Int,
    val title: String,
    val text: String,
    val trusted: Boolean = true
)

data class V8PsbmtResult(
    val status: V8PsbmtStatus,
    val type: V8PsbmtType,
    val offset: Int?,
    val confidence: Double,
    val cleanedLength: Int,
    val removedChars: Int,
    val noiseRatio: Double,
    val ms: Long,
    val evidence: Map<String, Any?>,
    val candidates: List<V8Candidate>,
    val cacheHit: Boolean = false,
    val needsFutureContext: Boolean = false
)

private fun V8PsbmtInput.cacheKey(): String {
    val digest = MessageDigest.getInstance("MD5")
    fun update(value: String) {
        digest.update(value.toByteArray(Charsets.UTF_8))
        digest.update(0)
    }
    fun updateChapter(role: String, chapter: V8ChapterContext) {
        update(role)
        update(chapter.index.toString())
        update(chapter.title)
        update(chapter.trusted.toString())
        update(chapter.text.length.toString())
        update(chapter.text)
    }
    update("previous")
    previousChapters.forEach { chapter -> updateChapter("p", chapter) }
    update("current")
    updateChapter("c", current)
    update("next")
    nextChapters.forEach { chapter -> updateChapter("n", chapter) }
    castProfileOverride?.cacheSignature?.let { signature ->
        update("cast")
        update(signature)
    }
    bigramProfileOverride?.let { profile ->
        update("bigram")
        update("${profile.referenceCount}:${"%.4f".format(profile.looMedian)}")
    }
    salientProfileOverride?.cacheSignature?.let { signature ->
        update("salient")
        update(signature)
    }
    worldFingerprintOverride?.cacheSignature?.let { signature ->
        update("world")
        update(signature)
    }
    narrationStyleOverride?.let { style ->
        update("narration")
        update("${style.totalPronouns}:${"%.4f".format(style.firstPersonRatio)}")
    }
    if (allReferenceTexts.isNotEmpty()) {
        update("allRefs")
        update(allReferenceTexts.size.toString())
        allReferenceTexts.forEach { text ->
            update(text.length.toString())
            update(text)
        }
    }
    peerMedianLength?.let { len ->
        update("peerLen")
        update(len.toString())
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
}

enum class V8PsbmtStatus {
    NORMAL,
    WRONG_CONFIRMED,
    SUSPECT_RECHECK_REQUIRED,
    INSUFFICIENT_CONTEXT,
    SOURCE_QUALITY_PROBLEM
}

enum class V8PsbmtType {
    NONE,
    PREFIX_SUFFIX_FOREIGN_TEXT,
    WHOLE_CHAPTER_FOREIGN_TEXT,
    POSSIBLE_TAIL_CLUSTER,
    INSUFFICIENT_CONTEXT,
    SOURCE_QUALITY_PROBLEM
}

data class V8Candidate(
    val offset: Int,
    val score: Double,
    val prefixSupport: Double,
    val prefixIdentity: Double,
    val suffixSupportMedian: Double,
    val suffixSemanticMedian: Double,
    val suffixIdentityMedian: Double,
    val suffixLowRatio: Double,
    val suffixSemanticLowRatio: Double,
    val longestLowRun: Int,
    val suffixIdentityLowRatio: Double,
    val localRupture: Double,
    val suffixRepeatRatio: Double,
    val belongDrop: Double,
    val identityDrop: Double,
    val futureTrusted: Boolean,
    val futureSupport: Double,
    val futureIdentitySupport: Double,
    val futureFragmentRisk: Boolean,
    val futureRescue: Boolean,
    val tailRisk: Boolean,
    val suffixSafe: Boolean,
    val prefixBelongs: Boolean,
    val fragmentPrefixBelongs: Boolean,
    val suffixAbsolutelyLow: Boolean,
    val suffixDualStrongLow: Boolean,
    val dualStrongWrong: Boolean,
    val fragmentTail: Boolean,
    val lowThreshold: Double,
    val normalThreshold: Double,
    val semanticLowThreshold: Double,
    val identityLowThreshold: Double,
    val referenceMedian: Double
) {
    fun toEvidence(): Map<String, Any?> {
        return mapOf(
            "offset" to offset,
            "score" to score,
            "prefixSupport" to prefixSupport,
            "prefixIdentity" to prefixIdentity,
            "suffixSupportMedian" to suffixSupportMedian,
            "suffixSemanticMedian" to suffixSemanticMedian,
            "suffixIdentityMedian" to suffixIdentityMedian,
            "suffixLowRatio" to suffixLowRatio,
            "suffixSemanticLowRatio" to suffixSemanticLowRatio,
            "longestLowRun" to longestLowRun,
            "suffixIdentityLowRatio" to suffixIdentityLowRatio,
            "localRupture" to localRupture,
            "suffixRepeatRatio" to suffixRepeatRatio,
            "belongDrop" to belongDrop,
            "identityDrop" to identityDrop,
            "futureTrusted" to futureTrusted,
            "futureSupport" to futureSupport,
            "futureIdentitySupport" to futureIdentitySupport,
            "futureFragmentRisk" to futureFragmentRisk,
            "futureRescue" to futureRescue,
            "tailRisk" to tailRisk,
            "suffixSafe" to suffixSafe,
            "prefixBelongs" to prefixBelongs,
            "fragmentPrefixBelongs" to fragmentPrefixBelongs,
            "suffixAbsolutelyLow" to suffixAbsolutelyLow,
            "suffixDualStrongLow" to suffixDualStrongLow,
            "dualStrongWrong" to dualStrongWrong,
            "fragmentTail" to fragmentTail,
            "lowThreshold" to lowThreshold,
            "normalThreshold" to normalThreshold,
            "semanticLowThreshold" to semanticLowThreshold,
            "identityLowThreshold" to identityLowThreshold,
            "referenceMedian" to referenceMedian
        )
    }
}

private class V8Support(
    private val semanticSpace: V8SemanticSpace,
    private val identitySketch: V8IdentitySketch,
    private val config: V8PsbmtConfig
) {
    private val semanticCache = LinkedHashMap<String, Double>()
    private val membershipCache = LinkedHashMap<String, Double>()
    private val identityCache = LinkedHashMap<String, Double>()

    fun semantic(segment: String): Double {
        return semanticCache.getOrPut(segment) { semanticSpace.referenceSupport(segment) }
    }

    fun membership(segment: String): Double {
        return membershipCache.getOrPut(segment) {
            config.semanticWeight * semantic(segment) +
                config.identityWeight * identity(segment)
        }
    }

    fun identity(segment: String): Double {
        return identityCache.getOrPut(segment) { identitySketch.support(segment) }
    }

    fun referenceSemantic(window: String, referenceWindowIndex: Int): Double {
        return semanticSpace.referenceSelfSupport(window, referenceWindowIndex)
    }

    fun referenceIdentity(window: String, referenceWindowIndex: Int): Double {
        return identitySketch.supportExcludingChapter(window, semanticSpace.referenceChapterIndex(referenceWindowIndex))
    }

    fun referenceMembership(window: String, referenceWindowIndex: Int): Double {
        return config.semanticWeight * referenceSemantic(window, referenceWindowIndex) +
            config.identityWeight * referenceIdentity(window, referenceWindowIndex)
    }

    fun vectors(text: String): List<V8SparseVector> {
        return semanticSpace.segmentVectors(text)
    }

    fun crossSupport(left: String, rightVectors: List<V8SparseVector>): Double {
        return semanticSpace.crossSupport(left, rightVectors)
    }

    fun sketch(text: String): V8IdentitySketch {
        return V8IdentitySketch.build(listOf(text), semanticSpace.idf, config)
    }
}

private sealed class V8FutureEvidence {
    abstract val available: Boolean
    abstract val trusted: Boolean
    abstract val fragmentRisk: Boolean
    abstract fun suffixSupport(windows: List<V8Window>, support: V8Support?): Double
    abstract fun suffixIdentitySupport(windows: List<V8Window>): Double

    object Unavailable : V8FutureEvidence() {
        override val available = false
        override val trusted = false
        override val fragmentRisk = false
        override fun suffixSupport(windows: List<V8Window>, support: V8Support?): Double = 0.0
        override fun suffixIdentitySupport(windows: List<V8Window>): Double = 0.0
    }

    data class Available(
        val windows: List<V8Window>,
        val vectors: List<V8SparseVector>,
        val sketch: V8IdentitySketch,
        val trust: Double,
        override val fragmentRisk: Boolean,
        override val trusted: Boolean
    ) : V8FutureEvidence() {
        override val available = true

        override fun suffixSupport(windows: List<V8Window>, support: V8Support?): Double {
            if (vectors.isEmpty() || windows.isEmpty() || support == null) return 0.0
            return windows.map { window -> support.crossSupport(window.text, vectors) }.median()
        }

        override fun suffixIdentitySupport(windows: List<V8Window>): Double {
            if (windows.isEmpty()) return 0.0
            return windows.map { window -> sketch.support(window.text) }.median()
        }
    }
}

private data class V8Decision(
    val status: V8PsbmtStatus,
    val type: V8PsbmtType,
    val offset: Int?,
    val confidence: Double,
    val evidence: Map<String, Any?>
)

internal data class V8CleanText(
    val body: String,
    val removedChars: Int,
    val noiseRatio: Double,
    val embeddedHeadingOffsets: List<Int> = emptyList(),
    val sceneBreakOffsets: List<Int> = emptyList(),
    val keptLines: List<String> = emptyList(),
    val keptLineOffsets: List<Int> = emptyList()
)

internal data class V8PreparedCheck(
    val outcome: V8PreBgeOutcome,
    val cacheKey: String?,
    val fastPathSkipReason: String? = null
)

private data class V8FastPathEval(
    val result: V8PsbmtResult?,
    val skipReason: String? = null
)

internal sealed class V8PreBgeOutcome {
    data class Cached(val result: V8PsbmtResult) : V8PreBgeOutcome()
    data class Terminal(val result: V8PsbmtResult) : V8PreBgeOutcome()
    data class FastPath(val result: V8PsbmtResult) : V8PreBgeOutcome()
    data class Ready(val state: V8PreBgeState) : V8PreBgeOutcome()
}

internal data class V8PreBgeState(
    val current: V8CleanText,
    val references: List<String>,
    val castProfile: V8BookCastProfile,
    val refNarration: V8NarrationStyle,
    val bigramProfile: V8BigramProfile,
    val salientProfile: V8SalientNgramProfile,
    val worldFingerprint: V8WorldFingerprint,
    val currentNarration: V8NarrationStyle,
    val narrationPersonFlip: Boolean,
    val currentCast: V8CastChapterMatch?,
    val wholeSalient: V8SalientScore,
    val wholeWorld: V8WorldMatch,
    val titleKeywords: List<String>,
    val hasTailSceneBreak: Boolean,
    val embeddedHeadingOffsets: List<Int>,
    val midSpliceCandidate: V8MidSpliceEvalInput?
)

private data class V8TailProtectResult(
    val protected: Boolean,
    val reason: String?
)

internal data class V8MidSpliceEvalInput(
    val offset: Int,
    val prefixRatio: Double,
    val suffixRatio: Double,
    val suffixRawCosine: Double,
    val selfCosine: Double,
    val spatialCastTakeover: Boolean,
    val embeddedHeading: Boolean,
    val salientOrTripleGate: Boolean,
    val foreignLeadScore: Double,
    val foreignLeadName: String?,
    val prefixOwnScore: Double,
    val suffixOwnScore: Double,
    val suffixZeroWithPrefixCast: Boolean,
    val suffixPersonFlip: Boolean
) {
    companion object {
        fun fromSalient(res: V8SalientMidSpliceResult): V8MidSpliceEvalInput {
            return V8MidSpliceEvalInput(
                offset = res.offset,
                prefixRatio = res.prefixRatio,
                suffixRatio = res.suffixRatio,
                suffixRawCosine = res.suffixRawCos,
                selfCosine = res.selfCosine,
                spatialCastTakeover = res.spatialCastTakeover,
                embeddedHeading = res.embeddedHeading,
                salientOrTripleGate = res.salientGate,
                foreignLeadScore = res.foreignLeadScore,
                foreignLeadName = res.foreignLeadName,
                prefixOwnScore = res.prefixOwnScore,
                suffixOwnScore = res.suffixOwnScore,
                suffixZeroWithPrefixCast = res.suffixZeroWithPrefixCast,
                suffixPersonFlip = res.suffixPersonFlip
            )
        }

        fun fromLegacy(res: V8MidSpliceResult): V8MidSpliceEvalInput {
            return V8MidSpliceEvalInput(
                offset = res.offset,
                prefixRatio = res.prefixRatio,
                suffixRatio = res.suffixRatio,
                suffixRawCosine = res.suffixRawCosine,
                selfCosine = res.selfCosine,
                spatialCastTakeover = res.spatialCastTakeover,
                embeddedHeading = res.embeddedHeading,
                salientOrTripleGate = res.bigramTripleGate,
                foreignLeadScore = res.foreignLeadScore,
                foreignLeadName = res.foreignLeadName,
                prefixOwnScore = 0.0,
                suffixOwnScore = res.suffixOwnScore,
                suffixZeroWithPrefixCast = res.suffixOwnScore == 0.0,
                suffixPersonFlip = res.suffixPersonFlip
            )
        }
    }
}

private data class V8MidSpliceEvalResult(
    val confirmed: Boolean,
    val suspect: Boolean,
    val fusionProb: Double,
    val fusionLogit: Double,
    val tailProtected: Boolean,
    val tailProtectReason: String?,
    val sufWorldOwn: Double,
    val sufWorldForeignAll: Double
) {
    companion object {
        val NONE = V8MidSpliceEvalResult(
            confirmed = false,
            suspect = false,
            fusionProb = 0.0,
            fusionLogit = -10.0,
            tailProtected = false,
            tailProtectReason = null,
            sufWorldOwn = 0.0,
            sufWorldForeignAll = 0.0
        )
    }
}

private data class V8CachedRefSignals(
    val castProfile: V8BookCastProfile,
    val narrationStyle: V8NarrationStyle,
    val bigramProfile: V8BigramProfile,
    val salientProfile: V8SalientNgramProfile,
    val worldFingerprint: V8WorldFingerprint
)

private data class V8Calibration(
    val median: Double,
    val mad: Double,
    val lowThreshold: Double,
    val normalThreshold: Double,
    val prefixThreshold: Double,
    val futureTrustThreshold: Double,
    val semanticMedian: Double,
    val semanticMad: Double,
    val semanticLowThreshold: Double,
    val semanticNormalThreshold: Double,
    val identityMedian: Double,
    val identityMad: Double,
    val identityLowThreshold: Double,
    val identityReliable: Boolean,
    val futureIdentityThreshold: Double,
    val futureIdentityStrongThreshold: Double
)

private data class V8WholeChapter(
    val score: Double,
    val supportMedian: Double,
    val lowRatio: Double,
    val semanticMedian: Double,
    val semanticLowRatio: Double,
    val identityMedian: Double,
    val identityLowRatio: Double,
    val futureIdentitySupport: Double,
    val futureRescue: Boolean,
    val tailRisk: Boolean,
    val dualStrongWrong: Boolean,
    val suspectWrong: Boolean,
    val castReliable: Boolean = false,
    val castOwnScore: Double = 0.0,
    val castProtagHits: Int = 0,
    val castSupportHits: Int = 0,
    val castForeignLeadScore: Double = 0.0,
    val castForeignLeadName: String? = null,
    val castSharedForeignFuture: Boolean = false,
    val narrationPersonFlip: Boolean = false,
    val wholeBigramCos: Double = 0.0,
    val wholeBigramRatio: Double = 0.0,
    val wholeSalientCos: Double = 0.0,
    val wholeSalientRatio: Double = 0.0,
    val wholeWorldOwn: Double = 0.0,
    val wholeWorldForeignAll: Double = 0.0,
    val wholeFusionProb: Double = 0.0,
    val wholeFusionLogit: Double = -10.0,
    val dominantForeignOverride: Boolean = false
) {
    fun toEvidence(prefix: String): Map<String, Any?> {
        return mapOf(
            "${prefix}Score" to score,
            "${prefix}SupportMedian" to supportMedian,
            "${prefix}LowRatio" to lowRatio,
            "${prefix}SemanticMedian" to semanticMedian,
            "${prefix}SemanticLowRatio" to semanticLowRatio,
            "${prefix}IdentityMedian" to identityMedian,
            "${prefix}IdentityLowRatio" to identityLowRatio,
            "${prefix}FutureIdentitySupport" to futureIdentitySupport,
            "${prefix}FutureRescue" to futureRescue,
            "${prefix}TailRisk" to tailRisk,
            "${prefix}DualStrongWrong" to dualStrongWrong,
            "${prefix}CastReliable" to castReliable,
            "${prefix}CastOwnScore" to castOwnScore,
            "${prefix}CastProtagHits" to castProtagHits,
            "${prefix}CastSupportHits" to castSupportHits,
            "${prefix}CastForeignLeadScore" to castForeignLeadScore,
            "${prefix}CastForeignLeadName" to castForeignLeadName,
            "${prefix}CastSharedForeignFuture" to castSharedForeignFuture,
            "${prefix}NarrationPersonFlip" to narrationPersonFlip,
            "${prefix}BigramCos" to wholeBigramCos,
            "${prefix}BigramRatio" to wholeBigramRatio,
            "${prefix}SalientCos" to wholeSalientCos,
            "${prefix}SalientRatio" to wholeSalientRatio,
            "${prefix}WorldOwn" to wholeWorldOwn,
            "${prefix}WorldForeignAll" to wholeWorldForeignAll,
            "${prefix}FusionProb" to wholeFusionProb,
            "${prefix}FusionLogit" to wholeFusionLogit,
            "${prefix}DominantForeignOverride" to dominantForeignOverride
        )
    }
}

private data class V8Window(
    val start: Int,
    val end: Int,
    val text: String,
    val support: Double = 0.0,
    val identity: Double = 0.0,
    val semantic: Double = 0.0
) {
    fun withSupport(support: Double, identity: Double, semantic: Double): V8Window {
        return copy(support = support, identity = identity, semantic = semantic)
    }
}

private fun compact(text: String): String {
    return text.filterNot { char -> char.isWhitespace() }
}

internal fun v8CharVector(text: String): Map<String, Double> {
    val gramCounts = v8CharGramCounts(text, 2, 4)
    val norm = kotlin.math.sqrt(
        gramCounts.counts.values.sumOf { count ->
            count.toDouble() * count.toDouble()
        }
    )
    if (norm <= 0.0) return emptyMap()
    return gramCounts.counts.mapValues { (_, count) -> count.toDouble() / norm }
}

internal fun v8RepeatedNgramRatio(text: String): Double {
    val compactText = compact(text)
    val n = compactText.length
    if (n < 2) return 1.0
    val keys = LongArray(n)
    var total = 0
    var repeated = 0
    for (size in 2..4) {
        if (n < size) continue
        var count = 0
        for (index in 0..n - size) {
            val endIndex = index + size
            if (!containsCjk(compactText, index, endIndex)) continue
            var packed = 0L
            for (k in index until endIndex) {
                packed = (packed shl 16) or compactText[k].code.toLong()
            }
            keys[count++] = packed
        }
        total += count
        if (count > 1) {
            java.util.Arrays.sort(keys, 0, count)
            var i = 0
            while (i < count) {
                val value = keys[i]
                var j = i + 1
                while (j < count && keys[j] == value) {
                    j += 1
                }
                val runLen = j - i
                if (runLen > 1) {
                    repeated += runLen
                }
                i = j
            }
        }
    }
    if (total == 0) return 1.0
    return repeated.toDouble() / total
}

private fun v8CharGramCounts(text: String, minSize: Int, maxSize: Int): V8CharGramCounts {
    val compactText = compact(text)
    val counts = LinkedHashMap<String, Int>()
    var total = 0
    for (size in minSize..maxSize) {
        if (compactText.length < size) continue
        for (index in 0..compactText.length - size) {
            val endIndex = index + size
            if (!containsCjk(compactText, index, endIndex)) continue
            val gram = compactText.substring(index, endIndex)
            counts[gram] = (counts[gram] ?: 0) + 1
            total += 1
        }
    }
    return V8CharGramCounts(counts, total)
}

private fun containsCjk(text: String, startIndex: Int, endIndex: Int): Boolean {
    for (index in startIndex until endIndex) {
        if (text[index] in '\u4e00'..'\u9fff') return true
    }
    return false
}

private fun cosine(left: Map<String, Double>, right: Map<String, Double>): Double {
    if (left.isEmpty() || right.isEmpty()) return 0.0
    val smaller = if (left.size <= right.size) left else right
    val larger = if (left.size <= right.size) right else left
    var dot = 0.0
    smaller.forEach { (key, value) -> dot += value * (larger[key] ?: 0.0) }
    return dot.coerceIn(0.0, 1.0)
}

private data class V8CharGramCounts(
    val counts: LinkedHashMap<String, Int>,
    val total: Int
)

private fun List<Double>.median(): Double {
    if (isEmpty()) return 0.0
    val sorted = sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 1) {
        sorted[middle]
    } else {
        (sorted[middle - 1] + sorted[middle]) / 2.0
    }
}

private fun <T> List<T>.longestRun(predicate: (T) -> Boolean): Int {
    var best = 0
    var current = 0
    forEach { item ->
        if (predicate(item)) {
            current += 1
            best = max(best, current)
        } else {
            current = 0
        }
    }
    return best
}

@Suppress("unused")
private fun List<Long>.percentileLong(percentile: Double): Long {
    if (isEmpty()) return 0
    val sorted = sorted()
    return sorted[((sorted.size - 1) * percentile).roundToInt().coerceIn(0, sorted.lastIndex)]
}
