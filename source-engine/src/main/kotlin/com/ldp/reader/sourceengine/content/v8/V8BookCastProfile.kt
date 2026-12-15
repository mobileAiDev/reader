package com.ldp.reader.sourceengine.content.v8

import com.ldp.reader.sourceengine.catalog.ChapterNormalizer
import com.ldp.reader.sourceengine.content.STRICT_HTML_TAG_REGEX
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ln

enum class V8CastRole {
    PROTAGONIST,
    SUPPORTING,
    RELATED,
    ASSOCIATED
}

data class V8CastMember(
    val name: String,
    val role: V8CastRole,
    val chapterHits: Int,
    val totalHits: Int,
    val frameHits: Int,
    val weight: Double
)

data class V8CastChapterMatch(
    val ownScore: Double,
    val protagonistHits: Int,
    val supportingHits: Int,
    val relatedHits: Int,
    val associatedHits: Int,
    val matchedNames: List<String>,
    val foreignLeadScore: Double,
    val foreignLeadName: String?,
    val foreignLeadHits: Int
)

data class V8NarrationStyle(
    val firstPersonRatio: Double,
    val totalPronouns: Int,
    val reliable: Boolean
) {
    companion object {
        private val QUOTE_REGEX = Regex("""[“「『"][^”」』"]*[”」』"]""")

        fun analyze(text: String): V8NarrationStyle {
            val narration = QUOTE_REGEX.replace(text, "")
            val firstPerson = narration.count { char -> char == '我' }
            val thirdPerson = narration.count { char -> char == '他' || char == '她' }
            val total = firstPerson + thirdPerson
            return V8NarrationStyle(
                firstPersonRatio = if (total > 0) firstPerson.toDouble() / total else 0.0,
                totalPronouns = total,
                reliable = total >= MIN_RELIABLE_PRONOUNS
            )
        }

        fun combine(texts: List<String>): V8NarrationStyle {
            if (texts.isEmpty()) return V8NarrationStyle(0.0, 0, false)
            var firstPerson = 0
            var thirdPerson = 0
            texts.forEach { text ->
                val narration = QUOTE_REGEX.replace(text, "")
                narration.forEach { char ->
                    when (char) {
                        '我' -> firstPerson += 1
                        '他', '她' -> thirdPerson += 1
                    }
                }
            }
            val total = firstPerson + thirdPerson
            return V8NarrationStyle(
                firstPersonRatio = if (total > 0) firstPerson.toDouble() / total else 0.0,
                totalPronouns = total,
                reliable = total >= MIN_RELIABLE_REFERENCE_PRONOUNS
            )
        }

        fun isPersonFlip(reference: V8NarrationStyle, current: V8NarrationStyle): Boolean {
            if (!reference.reliable || !current.reliable) return false
            return abs(reference.firstPersonRatio - current.firstPersonRatio) >= PERSON_FLIP_MIN_DELTA
        }

        private const val MIN_RELIABLE_PRONOUNS = 12
        private const val MIN_RELIABLE_REFERENCE_PRONOUNS = 20
        private const val PERSON_FLIP_MIN_DELTA = 0.65
    }
}

class V8BookCastProfile(
    val members: List<V8CastMember>,
    val trustedChapterCount: Int,
    val reliable: Boolean,
    val referenceHitRatio: Double,
    val cacheSignature: String
) {
    private val superstringsByName: Map<String, List<String>> = members.associate { member ->
        member.name to members
            .filter { other -> other.name.length > member.name.length && other.name.contains(member.name) }
            .map { other -> other.name }
    }

    val protagonists: List<V8CastMember>
        get() = members.filter { member -> member.role == V8CastRole.PROTAGONIST }

    val supporting: List<V8CastMember>
        get() = members.filter { member -> member.role == V8CastRole.SUPPORTING }

    val related: List<V8CastMember>
        get() = members.filter { member -> member.role == V8CastRole.RELATED }

    val associated: List<V8CastMember>
        get() = members.filter { member -> member.role == V8CastRole.ASSOCIATED }

    fun match(text: String): V8CastChapterMatch {
        if (text.isBlank()) {
            return V8CastChapterMatch(0.0, 0, 0, 0, 0, emptyList(), 0.0, null, 0)
        }
        val rawCounts = HashMap<String, Int>(members.size * 2)
        members.forEach { member ->
            rawCounts[member.name] = countOccurrences(text, member.name)
        }

        var ownScore = 0.0
        var protagonistHits = 0
        var supportingHits = 0
        var relatedHits = 0
        var associatedHits = 0
        val matchedNames = ArrayList<String>()

        members.forEach { member ->
            val superCount = superstringsByName[member.name].orEmpty().sumOf { name -> rawCounts[name] ?: 0 }
            val count = (rawCounts[member.name] ?: 0) - superCount
            if (count > 0) {
                ownScore += ln(1.0 + count) * member.weight
                matchedNames.add(member.name)
                when (member.role) {
                    V8CastRole.PROTAGONIST -> protagonistHits += 1
                    V8CastRole.SUPPORTING -> supportingHits += 1
                    V8CastRole.RELATED -> relatedHits += 1
                    V8CastRole.ASSOCIATED -> associatedHits += 1
                }
            }
        }

        val (foreignScore, foreignName, foreignHits) = detectForeignLead(text)
        return V8CastChapterMatch(
            ownScore = ownScore,
            protagonistHits = protagonistHits,
            supportingHits = supportingHits,
            relatedHits = relatedHits,
            associatedHits = associatedHits,
            matchedNames = matchedNames,
            foreignLeadScore = foreignScore,
            foreignLeadName = foreignName,
            foreignLeadHits = foreignHits
        )
    }

    fun hasAnyOwnMember(text: String, startOffset: Int = 0): Boolean {
        if (members.isEmpty() || startOffset >= text.length) return false
        val safeStart = startOffset.coerceAtLeast(0)
        var sliced: String? = null
        for (member in members) {
            val name = member.name
            if (name.isEmpty()) continue
            if (isAlnumHandle(name)) {
                val s = sliced ?: (if (safeStart == 0) text else text.substring(safeStart)).also { sliced = it }
                if (countOccurrences(s, name) > 0) return true
            } else if (text.indexOf(name, safeStart) >= 0) {
                return true
            }
        }
        return false
    }

    fun hasBodyOwnCast(text: String, prefixSkipChars: Int = DEFAULT_BODY_PREFIX_SKIP_CHARS): Boolean {
        if (members.isEmpty() || text.isBlank()) return false
        val body = tailSliceForOwnershipCheck(text, prefixSkipChars)
        val matched = match(body)
        return matched.protagonistHits >= 1 || (matched.protagonistHits + matched.supportingHits) >= 2
    }

    fun hasTailOwnCast(text: String): Boolean = hasBodyOwnCast(text)

    fun tailSliceForOwnershipCheck(text: String, prefixSkipChars: Int = DEFAULT_BODY_PREFIX_SKIP_CHARS): String {
        if (text.length <= prefixSkipChars + MIN_BODY_TAIL_CHARS) return text
        val start = if (text.length > LONG_CHAPTER_TAIL_THRESHOLD) {
            maxOf(
                prefixSkipChars,
                text.length - maxOf(MIN_TAIL_OWN_SLICE_CHARS, (text.length * TAIL_OWN_FRACTION_PERCENT) / 100)
            )
        } else {
            prefixSkipChars
        }
        return text.substring(start.coerceIn(0, text.length))
    }

    fun lastOwnCastEndOffset(text: String): Int? {
        if (members.isEmpty() || text.isBlank()) return null
        var maxEnd = -1
        members.forEach { member ->
            if (member.role != V8CastRole.PROTAGONIST && member.role != V8CastRole.SUPPORTING) return@forEach
            val alnum = isAlnumHandle(member.name)
            var fromIndex = 0
            while (true) {
                val found = text.indexOf(member.name, fromIndex)
                if (found < 0) break
                val end = found + member.name.length
                if ((!alnum || isAlnumBoundaryMatch(text, found, end)) && end > maxEnd) {
                    maxEnd = end
                }
                fromIndex = end
            }
        }
        return maxEnd.takeIf { it >= 0 }
    }

    fun extendWithCleanChapters(cleanTexts: List<String>): V8BookCastProfile {
        if (!reliable || cleanTexts.isEmpty()) return this
        val candidates = LinkedHashMap<String, MutableCandidateStat>()
        cleanTexts.forEach { text ->
            if (!hasBodyOwnCast(text)) return@forEach
            val frames = extractChapterFrames(text)
            frames.forEach { (name, frameCount) ->
                if (frameCount < BRIDGE_MIN_CHAPTER_FRAME_HITS) return@forEach
                if (overlapsKnownMember(name)) return@forEach
                if (!looksLikeName(name, frameChapters = 1, frameHits = frameCount)) return@forEach
                val totalCount = countOccurrences(text, name)
                if (totalCount < BRIDGE_MIN_CHAPTER_RAW_HITS) return@forEach
                if (!coOccursInSameRegion(text, name)) return@forEach
                val stat = candidates.getOrPut(name) { MutableCandidateStat() }
                stat.chapterHits += 1
                stat.totalHits += totalCount
                stat.frameHits += frameCount
            }
        }
        return appendAssociatedCandidates(candidates)
    }

    fun discoverBridgedNames(
        cleanChapters: List<Pair<Int, String>>,
        maxGapChapters: Int = DEFAULT_BRIDGE_MAX_CHAPTER_GAP,
        allowAssociatedAnchors: Boolean = false
    ): BridgedCastResult {
        if (!reliable || cleanChapters.isEmpty()) {
            return BridgedCastResult(this, emptyMap())
        }
        val candidates = LinkedHashMap<String, MutableCandidateStat>()
        val sourceChaptersByName = LinkedHashMap<String, LinkedHashSet<Int>>()
        cleanChapters.forEach { (chapterIndex, text) ->
            val anchorOk = hasBodyOwnCast(text) || (
                allowAssociatedAnchors && associated.isNotEmpty() && run {
                    val tailMatch = match(tailSliceForOwnershipCheck(text))
                    tailMatch.associatedHits >= 1 && tailMatch.foreignLeadScore < HOP2_MAX_ANCHOR_FOREIGN_LEAD_SCORE
                }
                )
            if (!anchorOk) return@forEach
            val frames = extractChapterFrames(text)
            frames.forEach { (name, frameCount) ->
                if (frameCount < BRIDGE_MIN_CHAPTER_FRAME_HITS) return@forEach
                if (overlapsKnownMember(name)) return@forEach
                if (!looksLikeName(name, frameChapters = 1, frameHits = frameCount)) return@forEach
                val totalCount = countOccurrences(text, name)
                if (totalCount < BRIDGE_MIN_CHAPTER_RAW_HITS) return@forEach
                if (!coOccursInSameRegion(text, name, includeAssociated = allowAssociatedAnchors)) return@forEach
                val stat = candidates.getOrPut(name) { MutableCandidateStat() }
                stat.chapterHits += 1
                stat.totalHits += totalCount
                stat.frameHits += frameCount
                sourceChaptersByName.getOrPut(name) { LinkedHashSet() }.add(chapterIndex)
            }
        }
        val extended = appendAssociatedCandidates(candidates)
        val filteredSources = extended.associated
            .map { member -> member.name }
            .associateWith { name -> sourceChaptersByName[name].orEmpty().toSet() }
        return BridgedCastResult(extended, filteredSources, maxGapChapters)
    }

    fun subtractKnown(known: V8BookCastProfile): V8BookCastProfile {
        if (known.members.isEmpty() || members.isEmpty()) return this
        val filtered = members.filterNot { candidate -> known.overlapsKnownMember(candidate.name) }
        if (filtered.size == members.size) return this
        return V8BookCastProfile(
            members = filtered,
            trustedChapterCount = trustedChapterCount,
            reliable = filtered.isNotEmpty(),
            referenceHitRatio = referenceHitRatio,
            cacheSignature = signatureFor(filtered, trustedChapterCount, referenceHitRatio)
        )
    }

    private fun appendAssociatedCandidates(candidates: Map<String, MutableCandidateStat>): V8BookCastProfile {
        if (candidates.isEmpty()) return this
        val remainingSlots = (MAX_ASSOCIATED_MEMBERS - associated.size).coerceAtLeast(0)
        if (remainingSlots == 0) return this
        val additions = candidates.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, MutableCandidateStat>> { it.value.chapterHits }
                    .thenByDescending { it.value.frameHits }
                    .thenByDescending { it.value.totalHits }
                    .thenByDescending { it.key.length }
            )
            .map { (name, stat) ->
                V8CastMember(
                    name = name,
                    role = V8CastRole.ASSOCIATED,
                    chapterHits = stat.chapterHits,
                    totalHits = stat.totalHits,
                    frameHits = stat.frameHits,
                    weight = ROLE_WEIGHT_ASSOCIATED
                )
            }
            .take(remainingSlots)
        if (additions.isEmpty()) return this
        val combined = members + additions
        return V8BookCastProfile(
            members = combined,
            trustedChapterCount = trustedChapterCount,
            reliable = reliable,
            referenceHitRatio = referenceHitRatio,
            cacheSignature = signatureFor(combined, trustedChapterCount, referenceHitRatio)
        )
    }

    private fun coOccursInSameRegion(
        text: String,
        candidate: String,
        includeAssociated: Boolean = false
    ): Boolean {
        val candPositions = findAllOccurrences(text, candidate)
        if (candPositions.isEmpty()) return false
        val ownPositions = ArrayList<Int>()
        members.forEach { member ->
            if (member.role == V8CastRole.PROTAGONIST ||
                member.role == V8CastRole.SUPPORTING ||
                (includeAssociated && member.role == V8CastRole.ASSOCIATED)
            ) {
                ownPositions.addAll(findAllOccurrences(text, member.name))
            }
        }
        if (ownPositions.isEmpty()) return false
        return candPositions.any { candPos ->
            ownPositions.any { ownPos -> abs(candPos - ownPos) <= CO_OCCURRENCE_MAX_CHAR_GAP }
        }
    }

    private fun findAllOccurrences(text: String, needle: String): List<Int> {
        if (needle.isEmpty() || text.length < needle.length) return emptyList()
        val alnum = isAlnumHandle(needle)
        val offsets = ArrayList<Int>()
        var fromIndex = 0
        while (true) {
            val found = text.indexOf(needle, fromIndex)
            if (found < 0) break
            val end = found + needle.length
            if (!alnum || isAlnumBoundaryMatch(text, found, end)) {
                offsets.add(found)
            }
            fromIndex = end
        }
        return offsets
    }

    private fun overlapsKnownMember(name: String): Boolean {
        return members.any { member ->
            member.name == name || member.name.contains(name) || name.contains(member.name)
        }
    }

    private fun detectForeignLead(text: String): Triple<Double, String?, Int> {
        val frames = extractChapterFrames(text)
        var bestScore = 0.0
        var bestName: String? = null
        var bestHits = 0
        frames.forEach { (candidate, frameHits) ->
            if (frameHits < FOREIGN_LEAD_MIN_FRAME_HITS) return@forEach
            if (overlapsKnownMember(candidate)) return@forEach
            if (!looksLikeName(candidate, frameChapters = 1, frameHits = frameHits)) return@forEach
            val rawCount = countOccurrences(text, candidate)
            if (rawCount < FOREIGN_LEAD_MIN_RAW_HITS) return@forEach
            val score = ln(1.0 + rawCount) * ln(1.0 + frameHits)
            if (score > bestScore) {
                bestScore = score
                bestName = candidate
                bestHits = rawCount
            }
        }
        return Triple(bestScore, bestName, bestHits)
    }

    data class BridgedCastResult(
        val profile: V8BookCastProfile,
        val sourceChaptersByAssociatedName: Map<String, Set<Int>>,
        val maxGapChapters: Int = DEFAULT_BRIDGE_MAX_CHAPTER_GAP
    ) {
        fun canRescueChapter(chapterIndex: Int, chapterText: String): Boolean {
            if (sourceChaptersByAssociatedName.isEmpty()) return false
            return sourceChaptersByAssociatedName.any { (name, sourceIndexes) ->
                countOccurrences(chapterText, name) > 0 &&
                    sourceIndexes.any { sourceIndex -> abs(chapterIndex - sourceIndex) <= maxGapChapters }
            }
        }
    }

    private data class MutableCandidateStat(
        var chapterHits: Int = 0,
        var totalHits: Int = 0,
        var frameHits: Int = 0
    )

    companion object {
        fun build(
            referenceTexts: List<String>,
            bookTitle: String = "",
            referenceTitles: List<String> = emptyList()
        ): V8BookCastProfile {
            val cleanedRefs = referenceTexts.map { text -> normalizeForScan(text) }
                .filter { text -> text.length >= MIN_REFERENCE_TEXT_CHARS }
            val n = cleanedRefs.size
            if (n == 0) {
                return V8BookCastProfile(emptyList(), 0, false, 0.0, "empty")
            }

            val frameChapterCounts = LinkedHashMap<String, Int>()
            val frameTotalHits = LinkedHashMap<String, Int>()
            val standaloneAlnumCounts = LinkedHashMap<String, Int>()
            val standaloneAlnumChapters = LinkedHashMap<String, Int>()
            val rawChapterHitsByText = ArrayList<Set<String>>(n)

            cleanedRefs.forEach { text ->
                val frames = extractChapterFrames(text, filterSingleTextCohesion = false)
                frames.forEach { (candidate, count) ->
                    frameChapterCounts[candidate] = (frameChapterCounts[candidate] ?: 0) + 1
                    frameTotalHits[candidate] = (frameTotalHits[candidate] ?: 0) + count
                }
                val alnumInChapter = extractStandaloneAlnumHandles(text)
                alnumInChapter.forEach { (handle, count) ->
                    standaloneAlnumChapters[handle] = (standaloneAlnumChapters[handle] ?: 0) + 1
                    standaloneAlnumCounts[handle] = (standaloneAlnumCounts[handle] ?: 0) + count
                }
            }

            val qualifiedNames = LinkedHashSet<String>()
            frameTotalHits.keys.forEach { candidate ->
                if (looksLikeName(
                        s = candidate,
                        frameChapters = frameChapterCounts[candidate] ?: 0,
                        frameHits = frameTotalHits[candidate] ?: 0
                    )
                ) {
                    qualifiedNames.add(candidate)
                }
            }
            standaloneAlnumChapters.forEach { (handle, chHits) ->
                val tot = standaloneAlnumCounts[handle] ?: 0
                if (chHits >= 2 && tot >= ALNUM_STANDALONE_MIN_HITS) {
                    qualifiedNames.add(handle)
                }
            }

            val rawChapterCounts = LinkedHashMap<String, Int>()
            val rawTotalHits = LinkedHashMap<String, Int>()
            qualifiedNames.forEach { candidate ->
                var chaptersWithHit = 0
                var total = 0
                cleanedRefs.forEach { text ->
                    val count = countOccurrences(text, candidate)
                    if (count > 0) {
                        chaptersWithHit += 1
                        total += count
                    }
                }
                if (chaptersWithHit > 0) {
                    rawChapterCounts[candidate] = chaptersWithHit
                    rawTotalHits[candidate] = total
                }
            }

            val minChapters = if (n >= 3) 2 else 1
            val corpusMinCohesiveHits = if (n >= 3) COHESIVE_MIDDLE_MIN_HITS_CORPUS else COHESIVE_MIDDLE_MIN_HITS_SINGLE
            val keptCandidates = rawChapterCounts.keys.filter { candidate ->
                val chHits = rawChapterCounts[candidate] ?: 0
                val fh = frameTotalHits[candidate] ?: 0
                val rh = rawTotalHits[candidate] ?: 0
                if (isAlnumHandle(candidate)) {
                    chHits >= minChapters && (fh >= 2 || (candidate[0] in 'A'..'Z' && rh >= ALNUM_STANDALONE_MIN_HITS))
                } else {
                    chHits >= minChapters &&
                        (fh >= 2 || rh >= 3) &&
                        hasMiddleFunctionCohesion(candidate, cleanedRefs, rh, corpusMinCohesiveHits)
                }
            }.sortedWith(
                compareByDescending<String> { candidate -> rawChapterCounts[candidate] ?: 0 }
                    .thenByDescending { candidate -> frameTotalHits[candidate] ?: 0 }
                    .thenByDescending { candidate -> rawTotalHits[candidate] ?: 0 }
                    .thenByDescending { candidate -> candidate.length }
            )

            val deduplicated = ArrayList<String>()
            keptCandidates.forEach { candidate ->
                val candHits = rawTotalHits[candidate] ?: 0
                val redundant = deduplicated.any { existing ->
                    val existingHits = rawTotalHits[existing] ?: 0
                    val shortInsideLong = existing.contains(candidate) &&
                        candHits <= (existingHits * ALIAS_REDUNDANCY_RATIO).toInt().coerceAtLeast(existingHits + 1)
                    val noisyLongerWrapper = candidate.contains(existing) &&
                        candHits <= (existingHits * NOISY_WRAPPER_RATIO) &&
                        !candidate.hasHonorificSuffix()
                    val shiftedTailFragment = existing.length == 3 &&
                        candidate.length == 3 &&
                        candidate.startsWith(existing.substring(1)) &&
                        candHits <= (existingHits * NOISY_WRAPPER_RATIO) &&
                        !candidate.hasHonorificSuffix()
                    shortInsideLong || noisyLongerWrapper || shiftedTailFragment
                }
                if (!redundant) deduplicated.add(candidate)
            }

            val titleCorpus = (listOf(bookTitle) + referenceTitles)
                .filter { title -> title.isNotBlank() }
                .joinToString("\n")
            val scoredNames = deduplicated.map { name ->
                val chHits = rawChapterCounts[name] ?: 0
                val rh = rawTotalHits[name] ?: 0
                val fh = frameTotalHits[name] ?: 0
                val coverage = chHits.toDouble() / n.toDouble()
                val titleBoost = if (titleCorpus.isNotBlank() && titleCorpus.contains(name)) TITLE_BOOST else 1.0
                val score = coverage * ln(1.0 + rh) * (1.0 + 0.3 * ln(1.0 + fh)) * titleBoost
                ScoredCandidate(name, score, chHits, rh, fh)
            }.sortedWith(
                compareByDescending<ScoredCandidate> { it.score }
                    .thenByDescending { it.chapterHits }
                    .thenByDescending { it.frameHits }
                    .thenBy { it.name }
            )

            val maxProtags = if (n >= MULTI_POV_REF_THRESHOLD) MULTI_POV_MAX_PROTAGONISTS else MAX_PROTAGONISTS
            val minProtagCoverage = if (n >= MULTI_POV_REF_THRESHOLD) MULTI_POV_PROTAGONIST_MIN_COVERAGE else PROTAGONIST_MIN_COVERAGE
            val protagonists = scoredNames
                .take(maxProtags)
                .filter { item ->
                    item.chapterHits.toDouble() / n.toDouble() >= minProtagCoverage &&
                        item.totalHits >= n * PROTAGONIST_MIN_AVG_HITS
                }
                .ifEmpty {
                    scoredNames.firstOrNull()?.takeIf { item ->
                        item.chapterHits.toDouble() / n.toDouble() >= FALLBACK_PROTAGONIST_MIN_COVERAGE &&
                            item.totalHits >= FALLBACK_PROTAGONIST_MIN_HITS
                    }?.let { item -> listOf(item) }.orEmpty()
                }
            val protagNames = protagonists.map { it.name }.toSet()

            val supporting = scoredNames
                .filter { item -> item.name !in protagNames && item.chapterHits >= minChapters }
                .take(MAX_SUPPORTING_MEMBERS)
            val supportNames = supporting.map { it.name }.toSet()

            val relatedCharacters = scoredNames
                .filter { item -> item.name !in protagNames && item.name !in supportNames }
                .take(MAX_RELATED_CHARACTERS)
            val characterNames = protagNames + supportNames + relatedCharacters.map { it.name }

            val worldNouns = extractWorldProperNouns(cleanedRefs, n, characterNames)

            val members = buildList {
                protagonists.forEach { item ->
                    add(
                        V8CastMember(
                            name = item.name,
                            role = V8CastRole.PROTAGONIST,
                            chapterHits = item.chapterHits,
                            totalHits = item.totalHits,
                            frameHits = item.frameHits,
                            weight = ROLE_WEIGHT_PROTAGONIST
                        )
                    )
                }
                supporting.forEach { item ->
                    add(
                        V8CastMember(
                            name = item.name,
                            role = V8CastRole.SUPPORTING,
                            chapterHits = item.chapterHits,
                            totalHits = item.totalHits,
                            frameHits = item.frameHits,
                            weight = ROLE_WEIGHT_SUPPORTING
                        )
                    )
                }
                relatedCharacters.forEach { item ->
                    add(
                        V8CastMember(
                            name = item.name,
                            role = V8CastRole.RELATED,
                            chapterHits = item.chapterHits,
                            totalHits = item.totalHits,
                            frameHits = item.frameHits,
                            weight = ROLE_WEIGHT_RELATED
                        )
                    )
                }
                worldNouns.forEach { item ->
                    add(
                        V8CastMember(
                            name = item.name,
                            role = V8CastRole.RELATED,
                            chapterHits = item.chapterHits,
                            totalHits = item.totalHits,
                            frameHits = item.frameHits,
                            weight = ROLE_WEIGHT_RELATED
                        )
                    )
                }
            }

            cleanedRefs.forEach { text ->
                val present = LinkedHashSet<String>()
                members.forEach { member ->
                    if (member.chapterHits >= minChapters && countOccurrences(text, member.name) > 0) {
                        present.add(member.name)
                    }
                }
                rawChapterHitsByText.add(present)
            }
            val memberChapterHits = members.associate { member -> member.name to member.chapterHits }
            val hitChapters = rawChapterHitsByText.count { hitsInChapter ->
                hitsInChapter.any { name -> (memberChapterHits[name] ?: 0) >= 2 }
            }
            val referenceHitRatio = if (n >= 2) {
                hitChapters.toDouble() / n.toDouble()
            } else {
                if (members.isNotEmpty()) 1.0 else 0.0
            }
            val reliable = n >= MIN_RELIABLE_CHAPTERS &&
                members.isNotEmpty() &&
                (protagonists.isNotEmpty() || supporting.size >= 2) &&
                referenceHitRatio >= MIN_RELIABLE_HIT_RATIO

            return V8BookCastProfile(
                members = members,
                trustedChapterCount = n,
                reliable = reliable,
                referenceHitRatio = referenceHitRatio,
                cacheSignature = signatureFor(members, n, referenceHitRatio)
            )
        }

        fun filterConsistentReferences(
            chapters: List<V8ChapterInput>,
            minKeep: Int,
            bookTitle: String = ""
        ): List<V8ChapterInput> {
            if (chapters.size < 4 || chapters.size <= minKeep) return chapters
            val maxEvictions = (chapters.size - minKeep).coerceAtMost(MAX_OUTLIER_EVICTIONS)
            if (maxEvictions <= 0) return chapters

            val normalizedContents = chapters.map { normalizeForScan(it.content) }
            val maxPairwiseSalient = V8SalientNgramProfile.maxPairwiseCosines(normalizedContents)
            val sortedPairwise = maxPairwiseSalient.sortedArray()
            val medianMaxPairwise = sortedPairwise[sortedPairwise.size / 2]

            val scored = chapters.indices.map { excludedIdx ->
                val remaining = chapters.filterIndexed { idx, _ -> idx != excludedIdx }
                val profile = build(
                    referenceTexts = remaining.map { it.content },
                    bookTitle = bookTitle,
                    referenceTitles = remaining.map { it.title }
                )
                if (!profile.reliable || profile.referenceHitRatio < OUTLIER_MIN_REST_HIT_RATIO) {
                    excludedIdx to null
                } else {
                    excludedIdx to profile.match(normalizedContents[excludedIdx])
                }
            }

            val outlierIndices = scored
                .mapNotNull { (idx, match) ->
                    val foreignOutlier = match != null &&
                        match.ownScore == 0.0 &&
                        match.foreignLeadScore >= OUTLIER_FOREIGN_LEAD_THRESHOLD
                    val salientIsolatedOutlier = medianMaxPairwise >= OUTLIER_SALIENT_RELIABLE_MEDIAN &&
                        maxPairwiseSalient[idx] < OUTLIER_MAX_PAIRWISE_SALIENT_COS &&
                        (match == null || match.protagonistHits == 0)
                    when {
                        foreignOutlier -> idx to (100.0 + match!!.foreignLeadScore)
                        salientIsolatedOutlier -> idx to (10.0 + (OUTLIER_MAX_PAIRWISE_SALIENT_COS - maxPairwiseSalient[idx]))
                        else -> null
                    }
                }
                .sortedByDescending { it.second }
                .take(maxEvictions)
                .map { it.first }
                .toSet()

            if (outlierIndices.isEmpty()) return chapters
            return chapters.filterIndexed { idx, _ -> idx !in outlierIndices }
        }

        private fun extractWorldProperNouns(
            cleanedRefs: List<String>,
            chapterCount: Int,
            characterNames: Set<String>
        ): List<ScoredCandidate> {
            if (chapterCount < 2) return emptyList()
            val worldChapterCounts = LinkedHashMap<String, Int>()
            val worldTotalHits = LinkedHashMap<String, Int>()
            cleanedRefs.forEach { text ->
                val chapterMap = LinkedHashMap<String, Int>()
                WORLD_NOUN_PATTERN.findAll(text).forEach { match ->
                    val cand = cleanWorldNoun(match.groupValues[1]) ?: return@forEach
                    chapterMap[cand] = (chapterMap[cand] ?: 0) + 1
                }
                chapterMap.forEach { (noun, count) ->
                    worldChapterCounts[noun] = (worldChapterCounts[noun] ?: 0) + 1
                    worldTotalHits[noun] = (worldTotalHits[noun] ?: 0) + count
                }
            }
            return worldChapterCounts.entries
                .asSequence()
                .filter { (noun, chHits) ->
                    chHits >= 2 &&
                        (worldTotalHits[noun] ?: 0) >= 3 &&
                        characterNames.none { charName -> charName.contains(noun) || noun.contains(charName) }
                }
                .map { (noun, chHits) ->
                    val rh = worldTotalHits[noun] ?: 0
                    val score = (chHits.toDouble() / chapterCount.toDouble()) * ln(1.0 + rh)
                    ScoredCandidate(noun, score, chHits, rh, chHits)
                }
                .sortedWith(
                    compareByDescending<ScoredCandidate> { it.chapterHits }
                        .thenByDescending { it.totalHits }
                        .thenByDescending { it.name.length }
                )
                .take(MAX_WORLD_MEMBERS)
                .toList()
        }

        private fun cleanWorldNoun(raw: String): String? {
            var s = raw
            while (s.length > 3 && s[0] in WORLD_LEAD_TRIM) {
                s = s.substring(1)
            }
            if (s.length !in 3..4) return null
            if (s in GENERIC_WORLD_NOUNS || s in STOP_WORDS || isGenericRealmNoun(s)) return null
            if (s.any { ch -> ch in HARD_STOP_CHARS || ch in NUMERAL_CHARS }) return null
            if (s[0] in WORLD_BAD_FIRST_CHARS) return null
            return s
        }

        private fun extractChapterFrames(
            text: String,
            filterSingleTextCohesion: Boolean = true
        ): Map<String, Int> {
            val counts = LinkedHashMap<String, Int>()
            SUBJ_PATTERN.findAll(text).forEach { match ->
                val cand = cleanCandidate(match.groupValues[1]) ?: return@forEach
                counts[cand] = (counts[cand] ?: 0) + 2
            }
            OBJ_PATTERN.findAll(text).forEach { match ->
                val cand = cleanCandidate(match.groupValues[1]) ?: return@forEach
                counts[cand] = (counts[cand] ?: 0) + 1
            }
            VOC_PATTERN.findAll(text).forEach { match ->
                val cand = cleanCandidate(match.groupValues[1]) ?: return@forEach
                counts[cand] = (counts[cand] ?: 0) + 1
            }
            if (containsAsciiLetter(text)) {
                text.lineSequence().forEach { line ->
                    if (isUrlOrCodeLine(line)) return@forEach
                    ALNUM_SUBJ_PATTERN.findAll(line).forEach { match ->
                        val cand = cleanAlnumCandidate(match.groupValues[1]) ?: return@forEach
                        counts[cand] = (counts[cand] ?: 0) + 2
                    }
                    ALNUM_OBJ_PATTERN.findAll(line).forEach { match ->
                        val cand = cleanAlnumCandidate(match.groupValues[1]) ?: return@forEach
                        counts[cand] = (counts[cand] ?: 0) + 1
                    }
                    ALNUM_VOC_PATTERN.findAll(line).forEach { match ->
                        val cand = cleanAlnumCandidate(match.groupValues[1]) ?: return@forEach
                        counts[cand] = (counts[cand] ?: 0) + 1
                    }
                }
            }
            if (filterSingleTextCohesion && counts.isNotEmpty()) {
                val iterator = counts.entries.iterator()
                while (iterator.hasNext()) {
                    val cand = iterator.next().key
                    if (requiresMiddleFunctionCohesion(cand) &&
                        !hasMiddleFunctionCohesion(
                            candidate = cand,
                            texts = listOf(text),
                            totalHits = countOccurrences(text, cand),
                            minHits = COHESIVE_MIDDLE_MIN_HITS_SINGLE
                        )
                    ) {
                        iterator.remove()
                    }
                }
            }
            return counts
        }

        private fun extractStandaloneAlnumHandles(text: String): Map<String, Int> {
            if (!containsAsciiLetter(text)) return emptyMap()
            val counts = LinkedHashMap<String, Int>()
            text.lineSequence().forEach { line ->
                if (isUrlOrCodeLine(line)) return@forEach
                ALNUM_HANDLE_PATTERN.findAll(line).forEach { match ->
                    val cand = cleanAlnumCandidate(match.groupValues[0]) ?: return@forEach
                    if (cand[0] in 'A'..'Z') {
                        counts[cand] = (counts[cand] ?: 0) + 1
                    }
                }
            }
            return counts
        }

        private fun cleanAlnumCandidate(raw: String): String? {
            if (raw.length !in 2..14) return null
            val low = raw.lowercase()
            if (low in ALNUM_STOP_WORDS || low in ROMAN_NUMERAL_STOPS) return null
            if (raw.all { it.isDigit() }) return null
            return raw
        }

        private fun containsAsciiLetter(text: String): Boolean {
            for (i in text.indices) {
                val c = text[i]
                if (c in 'A'..'Z' || c in 'a'..'z') return true
            }
            return false
        }

        private fun isUrlOrCodeLine(line: String): Boolean {
            val low = line.lowercase()
            return low.contains("http://") ||
                low.contains("https://") ||
                low.contains("www.") ||
                low.contains("function(") ||
                low.contains("();") ||
                low.contains("script")
        }

        private fun isAlnumHandle(s: String): Boolean {
            return s.isNotEmpty() && (s[0] in 'A'..'Z' || s[0] in 'a'..'z')
        }

        private fun isAlnumChar(c: Char): Boolean {
            return c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'
        }

        private fun isAlnumBoundaryMatch(text: String, start: Int, end: Int): Boolean {
            if (start > 0 && isAlnumChar(text[start - 1])) return false
            if (end < text.length && isAlnumChar(text[end])) return false
            return true
        }

        private fun cleanCandidate(raw: String): String? {
            var s = raw
            while (s.length >= 2 && s[0] in LEAD_TRIM) {
                if (s.length == 2 && s[0] == '向') break
                if (s.length == 2 && s[0] in SURNAMES && s[0] !in FORCE_LEADING_PREPS) break
                s = s.substring(1)
            }
            while (s.length >= 2 && s.last() in TRAIL_TRIM) {
                if (s.length == 2 && s[0] in SURNAMES && s.last() !in STRICT_TRAIL_CHARS) break
                s = s.substring(0, s.length - 1)
            }
            if (s.length == 4 && !s.hasCompoundSurname() && !s.hasHonorificSuffix()) {
                if (s[1] in SURNAMES && s[0] !in TRANSLIT_CHARS) {
                    s = s.substring(1)
                }
            }
            if (s.length !in 2..4) return null
            if (s in STOP_WORDS) return null
            if (isGenericRealmHonorific(s) || isGenericRealmNoun(s)) return null
            if (s.length == 3 && s.substring(1) in TRAILING_TWO_CHAR_STOPS) return null
            if (s.length == 3 && s[1] == s[2]) {
                if (s.substring(1) in ABB_ADVERB_TAILS || s[1] in HARD_STOP_CHARS || s[1] == '何') return null
                if (s[0] !in SURNAMES && s[0] !in AFFIX_NAME_CHARS && !s.hasHonorificSuffix()) return null
            }
            if ('何' in s && (s in QUESTION_HE_WORDS || s[0] != '何')) return null
            if (s.any { ch -> ch in HARD_STOP_CHARS }) {
                val allowedMiddleFunction = s.length == 3 &&
                    s[0] in SURNAMES &&
                    (s[1] in MIDDLE_FUNCTION_CHARS || s[1] in COHESIVE_MIDDLE_FUNCTION_CHARS) &&
                    s[2] !in HARD_STOP_CHARS
                if (!allowedMiddleFunction) return null
            }
            if (s.any { ch -> ch in NUMERAL_CHARS }) {
                if (s[0] in NUMERAL_CHARS || s.last() in MEASURE_CHARS) return null
                if (!(s.length == 3 && s[0] in SURNAMES)) return null
            }
            return if (s in STOP_WORDS || s.length < 2) null else s
        }

        private fun looksLikeName(s: String, frameChapters: Int, frameHits: Int): Boolean {
            if (isAlnumHandle(s)) {
                return cleanAlnumCandidate(s) != null && (frameHits >= 2 || (s[0] in 'A'..'Z' && frameChapters >= 2))
            }
            if (s.length in 2..3 && s[0] in SURNAMES) return true
            if (s.length in 3..4 && s.hasCompoundSurname()) return true
            if (s.length in 3..4 && s.hasHonorificSuffix() && s !in STOP_WORDS) return true
            if (s.length in 2..4 && s.count { ch -> ch in TRANSLIT_CHARS } >= maxOf(2, s.length - 1)) return true
            if (s.length == 2 && s[0] in AFFIX_NAME_CHARS && frameHits >= 2) return true
            if (s.length == 3 && s[1] == s[2] && s[0] in AFFIX_NAME_CHARS && frameHits >= 2) return true
            if (s.length in 2..3 && frameChapters >= 2 && frameHits >= 4) return true
            return false
        }

        private fun String.hasCompoundSurname(): Boolean {
            return length >= 3 && COMPOUND_SURNAMES.any { surname -> startsWith(surname) }
        }

        private fun String.hasHonorificSuffix(): Boolean {
            return length >= 3 && HONORIFIC_SUFFIXES.any { suffix -> endsWith(suffix) }
        }

        private fun isGenericRealmNoun(s: String): Boolean {
            if (s in REALM_PREFIXES) return true
            return s.length >= 3 &&
                (s.endsWith('期') || s.endsWith('境') || s.endsWith('层') || s.endsWith('重') || s.endsWith('阶')) &&
                s.dropLast(1) in REALM_PREFIXES
        }

        private fun isGenericRealmHonorific(s: String): Boolean {
            if (s in STOP_WORDS || s.length < 3) return false
            val matchedSuffix = HONORIFIC_SUFFIXES.firstOrNull { suffix -> s.endsWith(suffix) }
                ?: GENERIC_TITLE_SUFFIXES.firstOrNull { suffix -> s.endsWith(suffix) }
                ?: return false
            val prefix = s.removeSuffix(matchedSuffix)
            if (prefix in REALM_PREFIXES) return true
            if (prefix.length >= 2 && (prefix.endsWith('期') || prefix.endsWith('境')) &&
                prefix.dropLast(1) in REALM_PREFIXES
            ) {
                return true
            }
            return false
        }

        internal fun countOccurrences(text: String, needle: String): Int {
            if (needle.isEmpty() || text.length < needle.length) return 0
            val alnum = isAlnumHandle(needle)
            var count = 0
            var fromIndex = 0
            while (true) {
                val found = text.indexOf(needle, fromIndex)
                if (found < 0) break
                val end = found + needle.length
                if (!alnum || isAlnumBoundaryMatch(text, found, end)) {
                    count += 1
                }
                fromIndex = end
            }
            return count
        }

        private fun requiresMiddleFunctionCohesion(s: String): Boolean {
            return s.length == 3 &&
                s[0] in SURNAMES &&
                s[1] in COHESIVE_MIDDLE_FUNCTION_CHARS &&
                s[2] !in HARD_STOP_CHARS
        }

        private fun isCjkChar(ch: Char): Boolean {
            return ch in '\u4e00'..'\u9fff'
        }

        private fun countCjkPreceded(text: String, needle: String): Int {
            if (needle.isEmpty() || text.length <= needle.length) return 0
            var count = 0
            var fromIndex = 1
            while (true) {
                val found = text.indexOf(needle, fromIndex)
                if (found < 0) break
                if (isCjkChar(text[found - 1])) {
                    count += 1
                }
                fromIndex = found + 1
            }
            return count
        }

        private fun countCjkFollowed(text: String, needle: String): Int {
            if (needle.isEmpty() || text.length <= needle.length) return 0
            val maxStart = text.length - needle.length - 1
            if (maxStart < 0) return 0
            var count = 0
            var fromIndex = 0
            while (fromIndex <= maxStart) {
                val found = text.indexOf(needle, fromIndex)
                if (found < 0 || found > maxStart) break
                if (isCjkChar(text[found + needle.length])) {
                    count += 1
                }
                fromIndex = found + 1
            }
            return count
        }

        /**
         * Distinguishes real 3-char names containing a high-frequency function middle character
         * (e.g. X不Y / X为Y) from free grammatical phrases (e.g. 王不敢 / 陈为何) via bound-morpheme cohesion.
         */
        private fun hasMiddleFunctionCohesion(
            candidate: String,
            texts: List<String>,
            totalHits: Int,
            minHits: Int
        ): Boolean {
            if (!requiresMiddleFunctionCohesion(candidate)) return true
            if (totalHits < minHits) return false
            val xy = candidate.substring(0, 2)
            val yz = candidate.substring(1, 3)
            var cjkBeforeYz = 0
            var cjkAfterXy = 0
            texts.forEach { text ->
                cjkBeforeYz += countCjkPreceded(text, yz)
                cjkAfterXy += countCjkFollowed(text, xy)
            }
            if (cjkBeforeYz < totalHits || cjkAfterXy < totalHits) return false
            return (totalHits.toDouble() / cjkBeforeYz.toDouble()) >= COHESIVE_MIDDLE_MIN_RATIO &&
                (totalHits.toDouble() / cjkAfterXy.toDouble()) >= COHESIVE_MIDDLE_MIN_RATIO
        }

        fun isEmbeddedChapterHeadingLine(line: String, currentTitleOrdinal: Int?): Boolean {
            val trimmed = line.trim()
            if (trimmed.length < 3 || trimmed.length > EMBEDDED_HEADING_MAX_CHARS) return false
            if (!EMBEDDED_CHAPTER_HEADING_REGEX.matches(trimmed)) return false
            val lineOrdinal = CHAPTER_NORMALIZER.normalize(trimmed).ordinal
            return lineOrdinal == null ||
                (currentTitleOrdinal != null && lineOrdinal != currentTitleOrdinal && lineOrdinal != currentTitleOrdinal + 1)
        }

        fun extractEmbeddedChapterHeadingOffsets(rawText: String, currentTitle: String): List<Int> {
            val lines = normalizeForScan(rawText)
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map { line -> line.trim() }
                .filter { line -> line.isNotBlank() }
            if (lines.size < 4) return emptyList()
            val currentOrdinal = if (currentTitle.isNotBlank()) CHAPTER_NORMALIZER.normalize(currentTitle).ordinal else null
            val totalChars = lines.sumOf { it.length }
            val offsets = ArrayList<Int>()
            var bodyOffset = 0
            lines.forEachIndexed { idx, line ->
                if (idx in 2 until lines.lastIndex &&
                    bodyOffset >= 200 &&
                    (totalChars - bodyOffset) >= 300 &&
                    isEmbeddedChapterHeadingLine(line, currentOrdinal)
                ) {
                    offsets.add(bodyOffset)
                }
                bodyOffset += line.length
            }
            return offsets
        }

        internal fun extractStrongEntityNames(text: String, minRawHits: Int = 1): Set<String> {
            if (text.isBlank()) return emptySet()
            val normalized = normalizeForScan(text)
            val frames = extractChapterFrames(normalized)
            val out = LinkedHashSet<String>()
            frames.forEach { (cand, count) ->
                if (cand.length >= 2 &&
                    looksLikeName(cand, frameChapters = 1, frameHits = count) &&
                    (minRawHits <= 1 || countOccurrences(normalized, cand) >= minRawHits)
                ) {
                    out.add(cand)
                }
            }
            return out
        }

        internal fun extractCandidateNamesForCrossSource(text: String): Set<String> {
            return extractStrongEntityNames(text, minRawHits = 1)
        }

        internal fun extractRecurringFramedEntities(text: String, minFrameHits: Int = 2): Set<String> {
            if (text.isBlank()) return emptySet()
            val normalized = normalizeForScan(text)
            val frames = extractChapterFrames(normalized)
            val out = LinkedHashSet<String>()
            frames.forEach { (cand, count) ->
                if (cand.length in 2..4 &&
                    count >= minFrameHits &&
                    cand !in STOP_WORDS &&
                    cand !in GENERIC_WORLD_NOUNS &&
                    !isGenericRealmNoun(cand) &&
                    !isGenericRealmHonorific(cand) &&
                    (looksLikeName(cand, frameChapters = 1, frameHits = count) || cand.length in 2..3)
                ) {
                    out.add(cand)
                }
            }
            return out
        }

        private fun normalizeForScan(raw: String): String {
            if (raw.indexOf('<') < 0 && raw.indexOf("&nbsp;") < 0) return raw.trim()
            return raw
                .replace(HTML_BREAK_REGEX, "\n")
                .replace(HTML_TAG_REGEX, "")
                .replace("&nbsp;", " ")
                .trim()
        }

        private fun signatureFor(
            members: List<V8CastMember>,
            trustedChapterCount: Int,
            referenceHitRatio: Double
        ): String {
            val payload = buildString {
                append(trustedChapterCount).append('|')
                append("%.3f".format(referenceHitRatio)).append('|')
                members.forEach { member ->
                    append(member.name).append(':').append(member.role.ordinal).append(',')
                }
            }
            val bytes = MessageDigest.getInstance("MD5").digest(payload.toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { byte -> "%02x".format(byte) }
        }

        private data class ScoredCandidate(
            val name: String,
            val score: Double,
            val chapterHits: Int,
            val totalHits: Int,
            val frameHits: Int
        )

        private const val MIN_REFERENCE_TEXT_CHARS = 180
        private const val MIN_RELIABLE_CHAPTERS = 2
        private const val MIN_RELIABLE_HIT_RATIO = 0.50
        private const val MAX_PROTAGONISTS = 2
        private const val MULTI_POV_REF_THRESHOLD = 6
        private const val MULTI_POV_MAX_PROTAGONISTS = 4
        private const val MULTI_POV_PROTAGONIST_MIN_COVERAGE = 0.35
        private const val MAX_SUPPORTING_MEMBERS = 16
        private const val MAX_RELATED_CHARACTERS = 8
        private const val MAX_WORLD_MEMBERS = 14
        private const val MAX_ASSOCIATED_MEMBERS = 12
        private const val ALNUM_STANDALONE_MIN_HITS = 4
        private const val PROTAGONIST_MIN_COVERAGE = 0.50
        private const val PROTAGONIST_MIN_AVG_HITS = 1.5
        private const val FALLBACK_PROTAGONIST_MIN_COVERAGE = 0.40
        private const val FALLBACK_PROTAGONIST_MIN_HITS = 4
        private const val TITLE_BOOST = 1.15
        private const val ALIAS_REDUNDANCY_RATIO = 1.15
        private const val NOISY_WRAPPER_RATIO = 0.45
        private const val ROLE_WEIGHT_PROTAGONIST = 3.0
        private const val ROLE_WEIGHT_SUPPORTING = 1.5
        private const val ROLE_WEIGHT_RELATED = 0.9
        private const val ROLE_WEIGHT_ASSOCIATED = 0.9
        private const val DEFAULT_BODY_PREFIX_SKIP_CHARS = 350
        private const val MIN_BODY_TAIL_CHARS = 200
        private const val LONG_CHAPTER_TAIL_THRESHOLD = 750
        private const val MIN_TAIL_OWN_SLICE_CHARS = 420
        private const val TAIL_OWN_FRACTION_PERCENT = 38
        private const val CO_OCCURRENCE_MAX_CHAR_GAP = 450
        private const val EMBEDDED_HEADING_MAX_CHARS = 36
        private val CHAPTER_NORMALIZER = ChapterNormalizer()
        private val EMBEDDED_CHAPTER_HEADING_REGEX =
            Regex("""^第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话](?:$|[\s：:、，,.\-].{0,24}$)""")
        private const val BRIDGE_MIN_CHAPTER_FRAME_HITS = 3
        private const val BRIDGE_MIN_CHAPTER_RAW_HITS = 3
        private const val HOP2_MAX_ANCHOR_FOREIGN_LEAD_SCORE = 5.5
        private const val DEFAULT_BRIDGE_MAX_CHAPTER_GAP = 15
        private const val FOREIGN_LEAD_MIN_FRAME_HITS = 4
        private const val FOREIGN_LEAD_MIN_RAW_HITS = 3
        private const val MAX_OUTLIER_EVICTIONS = 2
        private const val OUTLIER_MIN_REST_HIT_RATIO = 0.75
        private const val OUTLIER_FOREIGN_LEAD_THRESHOLD = 4.0
        private const val OUTLIER_SALIENT_RELIABLE_MEDIAN = 0.12
        private const val OUTLIER_MAX_PAIRWISE_SALIENT_COS = 0.08

        private val HTML_BREAK_REGEX = Regex("""(?i)<\s*(?:br|/p)\s*/?\s*>""")
        private val HTML_TAG_REGEX = STRICT_HTML_TAG_REGEX

        private const val SUBJ_VERBS =
            "说道|笑道|冷笑道|沉声道|轻声道|低声道|问道|叹道|喝道|喊道|怒道|叫道|答道|回道|喃喃道|解释道|提醒道|吩咐道|回应道|反问道|追问道|惊呼道|苦笑道|淡淡道|微笑道|朗声道|开口道|缓缓道|继续道|补充道|打断道|" +
                "道：|说：|问：|笑：|喊：|叫：|叹：|" +
                "摇了摇头|点了点头|皱了皱眉|皱眉|眉头一皱|眉头微皱|挑了挑眉|微微一愣|微微一笑|微微点头|淡淡一笑|脸色一变|脸色微变|神色一变|面色一变|目光微沉|目光一凝|嘴角微扬|心中一动|心中暗道|心里暗道|深吸一口气|叹了口气|摆了摆手|笑了笑|愣了一下|沉默了|沉默片刻|" +
                "闻言|见状|一愣|一惊|一怔|冷哼一声|抱拳|拱手|行礼|点头|摇头|转身|起身|坐下|站在|抬头|低头|抬眼|睁开眼|闭上眼|眯起眼|" +
                "看向|望向|望着|盯着|看着|瞥了|扫了|瞪了|听着|听完|接过|收起|握紧|拿着|掏出|取出|拔出|祭出|拍了拍|拉住|走上前|走了过来|走了过去|" +
                "的目光|的眼神|的眉头|的嘴角|的脸上|的脸色|的神色|的声音|的身影|的手中|的心中|的心里|的脑海"
        private const val OBJ_PREPS =
            "看着|望着|盯着|瞥了|瞪了|拉住|扶起|拍了拍|打量着|询问|告诉|提醒|递给|交给|冲着|朝着|对着|看向|望向|对|向|朝|冲|问|唤|叫|喊|帮|替|陪|跟|被|让|将|把"
        private const val PUNCT_BREAK = """(?:$|[，。！？、；：“”‘’（）【】《》「」『』\s,.\-!?:])"""

        private val SUBJ_PATTERN = Regex("""([\u4e00-\u9fff]{2,4})(?=(?:$SUBJ_VERBS))""")
        private val OBJ_PATTERN = Regex("""(?:$OBJ_PREPS)([\u4e00-\u9fff]{2,4})(?=$PUNCT_BREAK|[的说问道笑也都在又就还便才])""")
        private val VOC_PATTERN = Regex("""[“「『]([\u4e00-\u9fff]{2,4})[，！、]""")
        private val ALNUM_HANDLE_PATTERN = Regex("""(?<![A-Za-z0-9_./:-])[A-Za-z][A-Za-z0-9_-]{1,13}(?![A-Za-z0-9_./:-])""")
        private val ALNUM_SUBJ_PATTERN = Regex("""(?<![A-Za-z0-9_./:-])([A-Za-z][A-Za-z0-9_-]{1,13})(?=(?:$SUBJ_VERBS))""")
        private val ALNUM_OBJ_PATTERN = Regex("""(?:$OBJ_PREPS)([A-Za-z][A-Za-z0-9_-]{1,13})(?=$PUNCT_BREAK|[的说问道笑也都在又就还便才])""")
        private val ALNUM_VOC_PATTERN = Regex("""[“「『]([A-Za-z][A-Za-z0-9_-]{1,13})[，！、]""")
        private val WORLD_NOUN_PATTERN = Regex("""([\u4e00-\u9fff]{1,3}(?:宗|门|派|阁|殿|峰|谷|观|寺|山|城|镇|村|崖|渊|岛|国|府|院|帮|盟|会|局|司|舰|基地|计划))""")

        private val LEAD_TRIM = setOf(
            '对', '向', '朝', '冲', '见', '听', '让', '把', '被', '连', '跟', '和', '与', '而', '但', '却', '若',
            '在', '从', '按', '照', '这', '那', '是', '都', '就', '又', '还', '很', '更', '最', '只', '才', '便',
            '已', '将', '正', '可', '能', '非', '不', '也', '我', '你', '他', '她', '它', '其', '此', '谁', '某',
            '一', '给', '帮', '替', '陪', '问', '叫', '唤', '喊', '看', '望', '盯', '到', '识', '认', '找', '等',
            '离', '走', '回', '进', '出', '坐', '站', '拉', '扶', '拍', '边'
        )
        private val FORCE_LEADING_PREPS = setOf(
            '对', '从', '在', '把', '被', '让', '给', '跟', '和', '与', '而', '但', '却', '若', '按', '照',
            '这', '那', '是', '都', '就', '又', '还', '很', '更', '最', '只', '才', '便', '已', '将', '正',
            '可', '能', '非', '不', '也', '我', '你', '他', '她', '它', '其', '此', '谁', '某', '一', '见',
            '听', '连', '替', '陪', '问', '叫', '唤', '喊', '看', '望', '盯', '朝', '冲', '到', '识', '认',
            '找', '等', '离', '走', '回', '进', '出', '坐', '站', '拉', '扶', '拍', '边'
        )
        private val TRAIL_TRIM = setOf(
            '的', '了', '着', '过', '们', '也', '都', '在', '又', '就', '还', '才', '便', '却', '则', '之',
            '知', '说', '道', '问', '笑', '看', '听', '想', '微', '轻', '缓', '急', '突', '忽', '手', '心',
            '眼', '脸', '眉', '口', '身', '中', '里', '上', '下', '前', '后', '旁', '边', '一', '不', '很',
            '太', '正', '地', '得', '将'
        )
        private val STRICT_TRAIL_CHARS = setOf(
            '的', '了', '着', '过', '们', '也', '都', '在', '又', '就', '还', '才', '便', '却', '则', '之',
            '知', '说', '道', '问', '笑', '看', '听', '想', '不', '一', '将'
        )
        private val HARD_STOP_CHARS = setOf(
            '的', '了', '着', '过', '是', '在', '有', '和', '与', '及', '或', '也', '都', '就', '还', '又',
            '很', '更', '最', '这', '那', '哪', '个', '些', '么', '吗', '呢', '啊', '吧', '把', '被', '从',
            '对', '为', '以', '而', '但', '却', '所', '其', '谁', '不', '我', '你', '他', '她', '它',
            '两', '几', '半', '每', '各', '怎'
        )
        private val QUESTION_HE_WORDS = setOf(
            "如何", "为何", "几何", "任何", "奈何", "缘何", "因何", "作何", "是何", "有何", "无何",
            "何人", "何事", "何时", "何处", "何必", "何故", "何苦", "何尝", "何况", "何止", "何等",
            "何方", "何须", "何不", "何曾", "何其", "何物", "何去", "何来", "何在", "何用", "何干",
            "何谓", "何解", "何从", "何堪", "何足", "何异", "何妨", "何至于", "何以"
        )
        private val ABB_ADVERB_TAILS = setOf(
            "巴巴", "睁睁", "狠狠", "翼翼", "诺诺", "洋洋", "哈哈", "丽丽", "慢慢", "默默", "大大",
            "悄悄", "茫茫", "漆漆", "冰冰", "眯眯", "吞吞", "匆匆", "甸甸", "腾腾", "冲冲", "森森",
            "沉沉", "昏昏", "幽幽", "惶惶", "凄凄", "惨惨", "凛凛",
            "刷刷", "呵呵", "嘿嘿", "嘻嘻", "彤彤", "溜溜", "滋滋"
        )
        private val MIDDLE_FUNCTION_CHARS = setOf('之', '以', '亦', '若', '如')
        private val COHESIVE_MIDDLE_FUNCTION_CHARS = setOf('不', '为', '其', '从', '与', '和', '有')
        private const val COHESIVE_MIDDLE_MIN_RATIO = 0.60
        private const val COHESIVE_MIDDLE_MIN_HITS_SINGLE = 2
        private const val COHESIVE_MIDDLE_MIN_HITS_CORPUS = 3
        private val NUMERAL_CHARS = setOf('零', '〇', '一', '二', '三', '四', '五', '六', '七', '八', '九', '十', '百', '千', '万', '亿')
        private val MEASURE_CHARS = setOf(
            '个', '人', '名', '位', '道', '声', '次', '步', '天', '年', '日', '月', '时', '分', '秒',
            '种', '件', '把', '条', '张', '座', '间', '片', '层', '重', '卷', '章', '回', '节', '岁',
            '斤', '尺', '丈', '里', '米'
        )
        private val AFFIX_NAME_CHARS = setOf('老', '小', '阿', '大')
        private val WORLD_LEAD_TRIM = setOf('座', '片', '个', '处', '那', '这', '某', '进', '出', '回', '到', '在', '往')
        private val WORLD_BAD_FIRST_CHARS = setOf('大', '小', '老', '新', '前', '后', '左', '右', '内', '外', '满', '全', '半', '数', '几', '每')

        private val SURNAMES = setOf(
            '赵', '钱', '孙', '李', '周', '吴', '郑', '王', '冯', '陈', '褚', '卫', '蒋', '沈', '韩', '杨',
            '朱', '秦', '尤', '许', '何', '吕', '施', '张', '孔', '曹', '严', '华', '金', '魏', '陶', '姜',
            '戚', '谢', '邹', '喻', '柏', '水', '窦', '章', '云', '苏', '潘', '葛', '奚', '范', '彭', '郎',
            '鲁', '韦', '昌', '马', '苗', '凤', '花', '方', '俞', '任', '袁', '柳', '酆', '鲍', '史', '唐',
            '费', '廉', '岑', '薛', '雷', '贺', '倪', '汤', '滕', '殷', '罗', '毕', '郝', '邬', '安', '常',
            '乐', '于', '时', '傅', '皮', '卞', '齐', '康', '伍', '余', '元', '卜', '顾', '孟', '平', '黄',
            '和', '穆', '萧', '尹', '姚', '邵', '湛', '汪', '祁', '毛', '禹', '狄', '米', '贝', '明', '臧',
            '计', '伏', '成', '戴', '谈', '宋', '茅', '庞', '熊', '纪', '舒', '屈', '项', '祝', '董', '梁',
            '杜', '阮', '蓝', '闵', '席', '季', '麻', '强', '贾', '路', '娄', '危', '江', '童', '颜', '郭',
            '梅', '盛', '林', '刁', '钟', '徐', '邱', '骆', '高', '夏', '蔡', '田', '樊', '胡', '凌', '霍',
            '虞', '万', '支', '柯', '管', '卢', '莫', '经', '房', '裘', '缪', '干', '解', '应', '宗', '丁',
            '宣', '邓', '郁', '单', '杭', '洪', '包', '诸', '左', '石', '崔', '吉', '钮', '龚', '程', '嵇',
            '邢', '滑', '裴', '陆', '荣', '翁', '荀', '羊', '惠', '甄', '曲', '家', '封', '芮', '储', '靳',
            '汲', '糜', '松', '井', '段', '富', '巫', '乌', '焦', '巴', '弓', '牧', '山', '谷', '车', '侯',
            '全', '班', '仰', '秋', '仲', '伊', '宫', '宁', '仇', '栾', '甘', '厉', '戎', '祖', '武', '符',
            '刘', '景', '詹', '束', '龙', '叶', '幸', '司', '韶', '郜', '黎', '蓟', '薄', '印', '宿', '白',
            '怀', '蒲', '从', '索', '籍', '赖', '卓', '蔺', '屠', '蒙', '池', '乔', '阴', '郁', '苍', '双',
            '闻', '莘', '党', '翟', '谭', '贡', '劳', '姬', '申', '扶', '堵', '冉', '宰', '雍', '桑', '桂',
            '濮', '牛', '寿', '通', '边', '扈', '燕', '冀', '浦', '尚', '农', '温', '别', '庄', '晏', '柴',
            '瞿', '阎', '充', '慕', '连', '茹', '习', '宦', '艾', '鱼', '容', '向', '古', '易', '慎', '戈',
            '廖', '庾', '终', '居', '衡', '步', '都', '耿', '满', '弘', '匡', '国', '文', '寇', '广', '禄',
            '东', '欧', '沃', '利', '蔚', '越', '夔', '隆', '师', '巩', '晁', '敖', '融', '冷', '辛', '阚',
            '简', '饶', '空', '曾', '沙', '养', '鞠', '须', '丰', '巢', '关', '相', '查', '后', '荆', '红',
            '游', '竺', '权', '盖', '益', '桓', '墨', '楚', '洛', '鬼', '寂', '风'
        )
        private val COMPOUND_SURNAMES = listOf(
            "欧阳", "太史", "端木", "上官", "司马", "东方", "独孤", "南宫", "闻人", "夏侯", "诸葛", "尉迟",
            "皇甫", "公孙", "慕容", "钟离", "长孙", "宇文", "司徒", "司空", "轩辕", "令狐", "百里", "呼延",
            "东郭", "西门", "拓跋", "纳兰", "完颜"
        )
        private val TRANSLIT_CHARS = setOf(
            '克', '莱', '恩', '阿', '米', '尔', '斯', '德', '维', '特', '罗', '伯', '安', '娜', '杰', '莉',
            '莎', '奥', '黛', '丽', '伦', '纳', '霍', '森', '梅', '班', '邓', '肯', '威', '廉', '查', '理',
            '艾', '玛', '乔', '治', '亚', '历', '山', '大', '弗', '兰', '伊', '白', '马', '丁', '布', '鲁',
            '汤', '姆', '约', '翰', '彼', '得', '保', '尼', '休', '福', '萨', '格', '拉', '诺', '卡', '巴',
            '托', '达', '菲', '哈', '吉', '科', '洛', '帕', '瑞', '塔', '瓦', '希', '扎', '莫', '雷', '迪',
            '凯', '蒂', '戴', '密', '逊', '沃', '贝'
        )
        private val REALM_PREFIXES = setOf(
            "炼气", "筑基", "结丹", "金丹", "元婴", "化神", "炼虚", "合体", "大乘", "渡劫",
            "先天", "宗师", "武圣", "天仙", "真仙", "金仙", "太乙", "大罗", "混元",
            "斗皇", "斗宗", "斗尊", "斗圣", "斗帝", "魂尊", "魂宗", "魂王", "魂帝", "魂圣",
            "灵境", "真境", "神境", "圣境", "仙境"
        )
        private val GENERIC_TITLE_SUFFIXES = listOf(
            "修士", "大能", "前辈", "道友", "尊者", "魔君", "妖王", "强者", "高手"
        )

        private val HONORIFIC_SUFFIXES = listOf(
            "道人", "真人", "真君", "仙子", "仙师", "老祖", "老怪", "老头", "大夫", "博士", "教授", "先生",
            "小姐", "公子", "郡主", "王爷", "公主", "将军", "队长", "师兄", "师姐", "师弟", "师妹", "师叔",
            "师伯", "长老", "掌门", "宗主", "夫人", "老爷", "少爷", "姑娘", "掌柜", "护法", "院长", "大师"
        )

        private val STOP_WORDS = setOf(
            "自己", "众人", "对方", "两人", "二人", "三人", "几人", "此人", "那人", "这人", "有人", "无人", "大家",
            "别人", "他人", "旁人", "外人", "来人", "敌人", "对手", "他们", "她们", "我们", "你们", "它们", "咱们",
            "彼此", "各自", "双方", "什么", "怎么", "如何", "为何", "哪里", "那里", "这里", "这边", "那边", "此时",
            "此刻", "当时", "如今", "现在", "以后", "以前", "之后", "之前", "刚才", "刚刚", "随后", "随即", "接着",
            "然后", "最后", "终于", "其实", "原来", "结果", "反正", "毕竟", "不过", "但是", "然而", "虽然", "因为",
            "所以", "如果", "要是", "假如", "哪怕", "就算", "既然", "只要", "只有", "无论", "不管", "而且", "并且",
            "甚至", "或者", "还是", "只是", "不是", "没有", "不会", "不能", "不用", "不必", "不知", "明白", "清楚",
            "觉得", "感觉", "以为", "认为", "似乎", "仿佛", "好像", "大概", "或许", "也许", "应该", "必须", "一定",
            "肯定", "当然", "自然", "果然", "确实", "实在", "真的", "居然", "竟然", "简直", "几乎", "完全", "彻底",
            "根本", "已经", "曾经", "一直", "总是", "经常", "偶尔", "突然", "忽然", "顿时", "立刻", "马上", "连忙",
            "急忙", "赶紧", "不由", "微微", "轻轻", "缓缓", "慢慢", "悄悄", "偷偷", "静静", "默默", "紧紧", "死死",
            "狠狠", "直直", "深深", "淡淡", "冷冷", "低声", "轻声", "沉声", "大声", "小声", "高声", "悄声", "恭声",
            "齐声", "冷声", "朗声", "厉声", "嘶声", "柔声", "哑声", "边低声", "轻笑", "微笑", "苦笑", "冷笑", "大笑",
            "摇头", "点头", "沉默", "开口", "说话", "回答", "问道", "说道", "起身", "转身", "抬头", "低头", "片刻",
            "良久", "半晌", "许久", "瞬间", "刹那", "同时", "一边", "一面", "重新", "再次", "继续", "开始", "结束",
            "停止", "少年", "少女", "青年", "中年", "老者", "老人", "老头", "老汉", "老妇", "男子", "女子", "男人",
            "女人", "汉子", "大汉", "孩童", "孩子", "小孩", "妇人", "丫头", "小子", "家伙", "东西", "人物", "存在",
            "身影", "背影", "人影", "黑影", "青年男子", "中年男子", "白衣女子", "黑衣男子", "灰衣老者", "马脸老者",
            "绿衣少女", "师兄", "师姐", "师弟", "师妹", "大师兄", "二师兄", "三师兄", "小师弟", "小师妹", "大师姐",
            "二师姐", "掌门师兄", "师娘", "师父", "师尊", "师傅", "师叔", "师伯", "师祖", "徒弟", "弟子", "长老",
            "掌门", "宗主", "门主", "阁主", "殿主", "峰主", "谷主", "观主", "族长", "家主", "少主", "圣女", "圣子",
            "仙子", "仙师", "道长", "道人", "真人", "真君", "散修", "修士", "魔修", "妖修", "前辈", "晚辈", "道友",
            "兄台", "公子", "小姐", "姑娘", "夫人", "老爷", "大人", "少爷", "殿下", "陛下", "皇帝", "太后", "皇后",
            "王爷", "世子", "郡主", "公主", "将军", "统领", "士兵", "侍卫", "护卫", "丫鬟", "婢女", "奴才", "太监",
            "大夫", "郎中", "先生", "老板", "掌柜", "伙计", "小二", "客人", "宾客", "村民", "百姓", "书生", "秀才",
            "和尚", "捕快", "官差", "官员", "医生", "护士", "病人", "警察", "警官", "队长", "副队", "队员", "局长",
            "老师", "教授", "博士", "院长", "校长", "学生", "同学", "同事", "经理", "总裁", "秘书", "司机", "保镖",
            "记者", "父亲", "母亲", "爸爸", "妈妈", "爹爹", "娘亲", "爷爷", "奶奶", "叔叔", "阿姨", "伯伯", "婶婶",
            "大叔", "小叔", "大伯", "二叔", "小姨", "大姨", "哥哥", "姐姐", "弟弟", "妹妹", "大哥", "二哥", "三哥",
            "大姐", "小妹", "兄弟", "姐妹", "儿子", "女儿", "丈夫", "妻子", "老婆", "老公", "朋友", "好友", "家人",
            "母女", "父子", "夫妻", "夫妇", "兄妹", "姐弟", "护法", "代表", "全身", "浑身", "满身", "周身", "金色",
            "银色", "白色", "黑色", "红色", "蓝色", "绿色", "紫色", "黄色", "青色", "灰色", "血色", "暗色", "脸色",
            "面色", "神色", "神情", "表情", "颜色", "厉害", "远方", "前方", "后方", "上方", "下方", "东方", "西方",
            "南方", "北方", "沙发", "茶几", "白痴", "笨蛋", "混蛋", "蠢货", "废物", "垃圾", "傻瓜", "微冷", "微寒",
            "微暖", "微红", "微白", "微沉", "微眯", "微动", "微变", "微皱", "遵命", "领命", "得令", "告辞", "失礼",
            "多谢", "承让", "不敢", "见谅", "抱歉", "打扰", "保重", "明月", "烈日", "骄阳", "星辰", "苍穹", "大地",
            "天空", "云层", "乌云", "出口", "入口", "门口", "窗口", "路口", "心中", "心里", "内心", "脑海", "意识",
            "目光", "眼神", "视线", "眉头", "嘴角", "声音", "嗓音", "语气", "话语", "话音", "气息", "气势", "灵气",
            "灵力", "真气", "真元", "修为", "境界", "实力", "力量", "光芒", "剑光", "刀光", "火焰", "身体", "身躯",
            "身子", "双手", "右手", "左手", "手指", "拳头", "手掌", "肩膀", "胸口", "后背", "脑袋", "头发", "眼睛",
            "双眸", "瞳孔", "脸上", "面上", "头上", "手中", "手里", "怀里", "怀中", "身上", "脚下", "面前", "眼前",
            "身后", "身旁", "身边", "旁边", "耳边", "周围", "四周", "远处", "近处", "空中", "半空", "天上", "地下",
            "地上", "地面", "房间", "屋里", "屋外", "门外", "门内", "窗外", "院子", "大厅", "大殿", "山洞", "洞府",
            "森林", "树林", "山谷", "山峰", "后山", "前山", "江湖", "天下", "世界", "天地", "人间", "空间", "时间",
            "时候", "地方", "位置", "方向", "距离", "速度", "动作", "样子", "模样", "事情", "问题", "情况", "消息",
            "线索", "秘密", "计划", "办法", "方法", "机会", "原因", "理由", "目的", "代价", "好处", "危险", "麻烦",
            "宝物", "法宝", "武器", "丹药", "灵石", "药材", "秘籍", "功法", "神通", "法术", "阵法", "符箓", "飞剑",
            "长剑", "衣服", "衣袖", "长袍", "桌子", "椅子", "床上", "茶杯", "手机", "电脑", "汽车", "脚步", "呼吸",
            "心跳", "空气", "阳光", "月光", "星光", "灯光", "夜色", "雨水", "风声", "雷声", "天气", "今天", "明天",
            "昨天", "今夜", "今晚", "晚上", "深夜", "清晨", "黄昏", "白天", "夜晚", "不错", "很好", "没事", "不好",
            "不行", "可以", "是的", "好的", "谢谢", "请问", "放心", "小心", "别动", "住手", "站住", "闭嘴", "快走",
            "快跑", "救命", "一旁", "一起", "一同", "一道", "一直", "一样", "一般", "一切", "所有", "全部", "整个",
            "半个", "几个", "多个", "两个", "三个", "唯一", "第一", "第二", "第三", "略作", "稍作", "思考", "犹豫",
            "思索", "沉吟", "喃喃", "自语", "暗暗", "顺便", "随便", "难怪", "幸好", "还好", "可惜", "真是", "倒是",
            "干脆", "索性", "勉强", "故意", "特意", "专门", "顺手", "随手", "亲手", "亲自", "单独", "独自", "互相",
            "相互", "人类", "地球", "宇宙", "太阳", "文明", "历史", "科学", "物理", "研究", "实验", "系统", "数据",
            "信息", "信号", "网络", "程序", "软件", "公司", "政府", "国家", "社会", "组织", "机构", "军方", "基地",
            "中心", "部门", "单位", "会议", "报告", "文件", "资料", "任务", "行动", "工作", "生活", "生命", "死亡",
            "未来", "过去", "真相", "事实", "现实", "梦想", "希望", "恐惧", "愤怒", "惊讶", "震惊", "疑惑", "困惑",
            "好奇", "兴奋", "紧张", "担心", "害怕", "无奈", "失望", "满意", "高兴", "开心", "难过", "伤心", "痛苦",
            "平静", "冷静", "严肃", "认真", "仔细", "简单", "复杂", "普通", "特殊", "奇怪", "诡异", "神秘", "可怕",
            "恐怖", "强大", "弱小", "重要", "关键", "主要", "基本", "正常", "异常", "明显", "模糊", "巨大", "微小",
            "漫长", "短暂", "年轻", "年老", "熟悉", "陌生", "安全", "自由", "命运", "意义", "价值", "关系", "影响",
            "变化", "发展", "过程", "状态", "程度", "范围", "条件", "环境", "气氛", "道门", "仙门", "宗门", "魔门",
            "正道", "魔道", "妖族", "人族", "魔族", "鬼族", "龙族", "武者", "凡人", "序列", "非凡", "神明", "天使",
            "恶魔", "怪物", "禁墟", "老道", "贫道", "在下", "老夫", "老朽", "本座", "本尊", "本王", "本官", "本宫",
            "小人", "奴婢", "属下", "卑职", "阁下", "诸位", "各位", "列位", "众位", "二位", "三位", "几名", "数名",
            "多名", "一名", "两名", "三名", "那名", "这名", "那个", "这个", "那些", "这些", "某种", "那种", "这种",
            "任何", "其他", "其余", "另外", "左右", "上下", "前后", "内外", "东西", "南北", "知道", "笑着", "说着",
            "看着", "听着", "想着", "安抚", "安慰", "安定", "平安", "平常", "平稳", "平时", "常见", "常人", "从来",
            "公平", "公正", "公开", "高大", "高低", "高亮", "光明", "光亮", "光滑", "白光", "金光", "红光", "青光",
            "黑光", "冷光", "寒光", "古怪", "古老", "古代", "温和", "温柔", "温暖", "寒冷", "冰冷", "冷漠", "冷淡",
            "江山", "山林", "花草", "木头", "石头", "黄金", "白银", "金钱", "文雅", "文章", "文字", "武功", "武力",
            "武艺", "马车", "马上", "龙吟", "风云", "风雨", "风雪", "雷电", "雷霆", "蓝天", "白云", "青山", "绿水",
            "黄河", "长江", "万里", "千里", "百年", "十年", "千年", "万年", "山混子",
            "皇上", "丞相", "太傅", "尚书", "侍郎", "知府", "县令", "巡抚", "钦差", "总督", "国师", "太子", "皇子",
            "娘娘", "贵妃", "嫔妃", "王妃", "夫君", "相公", "祖母", "祖父", "外公", "外婆", "表哥", "表姐", "表妹",
            "表弟", "嫂子", "姐夫", "妹夫", "姑姑", "姑父", "舅舅", "舅妈", "岳父", "岳母", "婆婆", "公公", "宿主",
            "玩家", "主播", "裁判", "教练", "解说", "粉丝", "网友", "舰长", "船长", "副官", "指挥官", "参谋", "司令",
            "团长", "营长", "连长", "排长", "班长", "首长", "长官", "元帅", "教官", "神父", "主教", "牧师", "骑士",
            "法师", "巫师", "爵士", "伯爵", "公爵", "侯爵", "子爵", "男爵",
            "村长", "药师", "卫兵", "石像", "失声", "宣纸", "中年人", "老年人", "年轻人", "爸妈", "父母", "家长", "成功", "失败",
            "小姑娘", "大姑娘", "解释", "家庙", "坚定", "教书先生", "老实", "哈哈", "呵呵", "嘿嘿", "平日", "平时",
            "后面", "前面", "里面", "外面", "包里", "警惕", "冷汗", "束缚", "仰头", "兄师弟", "货郎",
            "家里", "房里", "安静", "起来", "闻言", "下意识", "老大", "发现", "直接", "小小", "下去", "下来",
            "好意思", "后来", "干净", "吩咐", "双眼", "方面", "游戏", "安排", "大叫", "高手", "上来", "房门",
            "家族", "相信", "相比", "没好气", "小厮", "毕业", "转头", "悠悠", "脸期待", "小鬼", "条斯理",
            "管事", "应付", "解决", "试探", "成员", "引路人", "经脉", "经商", "古墓", "水面", "色如常",
            // 28 verified STOP_WORD_LEAK_AUDIT non-names
            "后退", "大吃", "没错", "干嘛", "房子", "武林", "高明", "老夫人", "大喝", "大喜",
            "路边", "前走", "无表情", "当即", "重重", "淡定", "家中", "包裹", "高高", "甘心",
            "恭敬", "时刻", "庞大", "幽幽", "诧异", "焦急", "后者", "大怒",
            // Generic Chinese common words + cultivation realms (no book-specific tokens)
            "双目", "大门", "包围", "感慨", "说罢", "阴阳", "强硬", "阴气",
            "扭头", "石板", "如此", "元素", "传音", "风暴", "提醒", "势力",
            "凌厉", "储物袋", "储物镯", "张口", "强行", "斟酌", "时机", "轰隆", "闻声", "沙哑",
            "封印", "心路", "钱袋", "枯骨", "金身",
            "女士", "房东", "上去", "大骂", "郑重",
            "冷不防", "冷不丁"
        ) + QUESTION_HE_WORDS

        internal val V5_STOP_WORDS: Set<String>
            get() = STOP_WORDS

        internal val ALNUM_STOP_WORDS: Set<String> = setOf(
            "http", "https", "www", "com", "net", "org", "cn", "html", "htm", "php", "jsp", "asp",
            "script", "function", "var", "let", "const", "return", "null", "true", "false", "undefined",
            "nbsp", "amp", "quot", "div", "span", "href", "src", "onclick", "document", "window",
            "vip", "svip", "app", "ok", "ps", "id", "qq", "pk", "hp", "mp", "xp", "exp", "lv", "npc",
            "boss", "bgm", "cg", "op", "ed", "tv", "pc", "usb", "cpu", "led", "wifi", "ai", "vr", "ar",
            "ui", "ux", "api", "sdk", "url", "ios", "mac", "win", "pdf", "txt", "jpg", "png", "gif",
            "mp3", "mp4", "kg", "km", "cm", "mm", "dm", "mg", "ml", "hz", "khz", "mhz", "ghz",
            "mb", "gb", "kb", "tb", "ms", "am", "pm", "fps", "dpi", "mvp", "ssr", "sr", "ur",
            "pvp", "pve", "max", "min", "no", "btw", "etc", "vs", "iq", "eq", "dna", "rna", "atm",
            "ceo", "cto", "cfo", "coo", "hr", "pr", "it",
            "the", "and", "for", "are", "but", "not", "you", "with", "this", "that", "from", "have",
            "one", "all", "what", "when", "where", "who", "why", "how", "yes", "she", "her",
            "his", "him", "its", "our", "out", "off", "way", "man", "day", "get", "got", "can", "will",
            "just", "like", "time", "know", "take", "see", "come", "over", "back", "only", "into",
            "your", "than", "then", "them", "some", "more", "very", "good", "well", "love", "life",
            "best", "last", "long", "make", "much", "most", "even", "also", "such", "here", "need",
            "want", "say", "said", "told", "look", "down", "chapter", "page", "index", "loading",
            "error", "alert", "console", "log", "push", "zj_bktj"
        )

        private val ROMAN_NUMERAL_STOPS: Set<String> = setOf(
            "ii", "iii", "iv", "vi", "vii", "viii", "ix", "xi", "xii", "xx"
        )
        private val TRAILING_TWO_CHAR_STOPS = setOf(
            "自己", "众人", "对方", "平静", "沉默", "点头", "摇头", "起身", "转身", "开口", "说道", "问道", "笑道",
            "冷笑", "苦笑", "微笑", "轻笑", "大笑", "低声", "轻声", "沉声", "大声", "失声", "仰头", "警惕", "坚定",
            "暗暗", "连忙", "急忙", "赶紧", "惊讶", "震惊", "疑惑", "诧异", "转头", "扭头", "回头", "抬头", "低头",
            "如此", "自主", "耐烦", "思议", "顿时", "立刻", "马上", "不由", "不禁", "微微", "轻轻", "缓缓", "慢慢",
            "悄悄", "默默"
        )

        private val GENERIC_WORLD_NOUNS = setOf(
            "宗门", "山门", "仙门", "魔门", "道门", "大门", "房门", "后门", "前门", "城门", "石门", "木门", "铁门",
            "山谷", "山峰", "山村", "小镇", "村庄", "城市", "城镇", "大殿", "偏殿", "宫殿", "正殿", "主殿", "书院",
            "学院", "医院", "法院", "院子", "前院", "后院", "庭院", "房间", "府邸", "洞府", "官府", "王府", "政府",
            "基地", "计划", "机会", "协会", "社会", "公司", "部门", "小山", "大山", "高山", "荒山", "深山", "青山",
            "后山", "前山", "半山", "悬崖", "山崖", "深渊", "海岛", "小岛", "国家", "全国", "王国", "帝国", "中国",
            "美国", "英国", "法国", "日本", "飞舰", "战舰", "星舰", "星门", "黑门", "师门", "内门", "外门", "同门",
            "掌门", "入门", "出门", "开门", "关门", "上门", "进门", "敲门", "守门", "衙门", "脑门", "命门", "法门",
            "玄门", "佛门", "名门", "寒门", "豪门", "旁门", "偏门", "暗门", "侧门", "正门", "西门", "东门", "南门",
            "北门", "一道", "一会", "不会", "就会", "也会", "还会", "才会", "大会", "误会", "体会", "领会", "理会",
            "聚会", "约会", "宴会", "盛会", "商会", "工会", "教会", "公会", "帮会", "盟会", "法会", "下山", "上山",
            "进山", "出山", "入山", "满山", "开山", "封山", "巡山", "靠山", "江山", "火山", "冰山", "雪山", "矿山",
            "灵山", "仙山", "名山", "群山", "荒城", "古城", "大城", "小城", "京城", "皇城", "王城", "都城", "内城",
            "外城", "主城", "边城", "县城", "省城", "满城", "全城", "出城", "进城", "入城", "回城", "攻城", "守城",
            "破城", "围城", "屠城", "倾城", "连城", "同城", "本城", "老城", "新城", "委员会", "研究院", "科学院",
            "公安局", "派出所", "司令部", "出口公司", "精神病院"
        )
    }
}
