package com.ldp.reader.sourceengine.content.v9

import kotlin.math.abs

/** Entity slot category used to desensitize surface proper nouns before V9 tokenization. */
enum class V9EntityType(val slotToken: String) {
    PER("[ENT_PER]"),
    LOC("[ENT_LOC]"),
    ORG("[ENT_ORG]")
}

/** A resolved character-offset span in the original text replaced by [type]. */
data class V9EntitySpan(
    val start: Int,
    val end: Int,
    val rawText: String,
    val type: V9EntityType
)

/** Result of desensitizing a single text string. */
data class V9DesensitizationResult(
    val text: String,
    val spans: List<V9EntitySpan>,
    val entityTypes: Map<String, V9EntityType>
)

/** Result of desensitizing a list of paragraphs while preserving paragraph boundaries. */
data class V9DesensitizedParagraphsResult(
    val paragraphs: List<String>,
    val entitiesByParagraph: List<Set<String>>,
    val entityTypes: Map<String, V9EntityType>
)

/**
 * Deterministic, domain-agnostic Chinese entity slot desensitizer (`[ENT_PER]`, `[ENT_LOC]`, `[ENT_ORG]`).
 *
 * Mirrored 1:1 with `ml/data/entity_desensitizer.py`: extracts high-confidence `PER`, `LOC`, and `ORG`
 * entities using structural dialogue-speaker, honorific, suffix, context-trigger, co-occurrence, and
 * recurring-candidate heuristics (zero hardcoded book, character, or site blacklists), then performs
 * single-pass longest-match-first slot replacement preserving paragraph structure and punctuation.
 */
class V9EntityDesensitizer {

    /**
     * Extracts domain-agnostic `PER`, `LOC`, and `ORG` candidate entities from [text] and [additionalContextTexts].
     */
    fun extractEntities(
        text: String,
        additionalContextTexts: List<String> = emptyList(),
        knownEntities: Map<String, V9EntityType> = emptyMap()
    ): Map<String, V9EntityType> {
        val paragraphs = splitParagraphs(text)
        return extractEntitiesFromParagraphs(paragraphs, additionalContextTexts, knownEntities)
    }

    /**
     * Extracts entities across [paragraphs] and [additionalContextTexts] without flattening paragraphs.
     */
    fun extractEntitiesFromParagraphs(
        paragraphs: List<String>,
        additionalContextTexts: List<String> = emptyList(),
        knownEntities: Map<String, V9EntityType> = emptyMap()
    ): Map<String, V9EntityType> {
        val allTexts = ArrayList<String>(additionalContextTexts.size + paragraphs.size)
        additionalContextTexts.forEach { t -> if (t.isNotBlank()) allTexts.add(t) }
        paragraphs.forEach { t -> if (t.isNotBlank()) allTexts.add(t) }
        if (allTexts.isEmpty() && knownEntities.isEmpty()) return emptyMap()

        val resolved = LinkedHashMap<String, V9EntityType>()
        if (allTexts.isNotEmpty()) {
            resolved.putAll(extractCatalog(allTexts))
        }
        knownEntities.forEach { (entity, type) ->
            val trimmed = entity.trim()
            if (trimmed.length >= 2 && !isReservedSlotToken(trimmed)) {
                resolved.putIfAbsent(trimmed, type)
            }
        }
        return resolved
    }

    /** Desensitizes [text] into slot tokens while preserving line breaks and punctuation. */
    fun desensitize(
        text: String,
        additionalContextTexts: List<String> = emptyList(),
        knownEntities: Map<String, V9EntityType> = emptyMap()
    ): V9DesensitizationResult {
        if (text.isEmpty()) {
            return V9DesensitizationResult("", emptyList(), emptyMap())
        }
        val entities = extractEntities(text, additionalContextTexts, knownEntities)
        if (entities.isEmpty()) {
            return V9DesensitizationResult(text, emptyList(), emptyMap())
        }
        val pattern = compileReplacer(entities) ?: return V9DesensitizationResult(text, emptyList(), entities)
        val spans = ArrayList<V9EntitySpan>()
        val rebuilt = StringBuilder(text.length)
        var cursor = 0
        pattern.findAll(text).forEach { m ->
            val raw = m.value
            val type = entities[raw] ?: return@forEach
            val start = m.range.first
            val end = m.range.last + 1
            if (start > cursor) {
                rebuilt.append(text, cursor, start)
            }
            rebuilt.append(type.slotToken)
            spans.add(V9EntitySpan(start, end, raw, type))
            cursor = end
        }
        if (cursor < text.length) {
            rebuilt.append(text, cursor, text.length)
        }
        return V9DesensitizationResult(rebuilt.toString(), spans, entities)
    }

    /** Desensitizes [paragraphs] 1-to-1, preserving exact paragraph order and punctuation. */
    fun desensitizeParagraphs(
        paragraphs: List<String>,
        additionalContextTexts: List<String> = emptyList(),
        knownEntities: Map<String, V9EntityType> = emptyMap()
    ): V9DesensitizedParagraphsResult {
        if (paragraphs.isEmpty()) {
            return V9DesensitizedParagraphsResult(emptyList(), emptyList(), emptyMap())
        }
        val entities = extractEntitiesFromParagraphs(paragraphs, additionalContextTexts, knownEntities)
        if (entities.isEmpty()) {
            return V9DesensitizedParagraphsResult(
                paragraphs = paragraphs,
                entitiesByParagraph = List(paragraphs.size) { emptySet() },
                entityTypes = emptyMap()
            )
        }
        val pattern = compileReplacer(entities)
            ?: return V9DesensitizedParagraphsResult(
                paragraphs = paragraphs,
                entitiesByParagraph = List(paragraphs.size) { emptySet() },
                entityTypes = entities
            )

        val outParagraphs = ArrayList<String>(paragraphs.size)
        val outEntities = ArrayList<Set<String>>(paragraphs.size)
        for (para in paragraphs) {
            if (para.isEmpty()) {
                outParagraphs.add(para)
                outEntities.add(emptySet())
                continue
            }
            val matchedSet = LinkedHashSet<String>()
            val replaced = pattern.replace(para) { matchResult ->
                val raw = matchResult.value
                val type = entities[raw]
                if (type != null) {
                    matchedSet.add(raw)
                    type.slotToken
                } else {
                    raw
                }
            }
            outParagraphs.add(replaced)
            outEntities.add(matchedSet)
        }
        return V9DesensitizedParagraphsResult(outParagraphs, outEntities, entities)
    }

    /** Convenience helper returning the desensitized text directly. */
    fun desensitizeText(text: String): String = desensitize(text).text

    private fun extractCatalog(allTexts: List<String>): Map<String, V9EntityType> {
        val frameHits = LinkedHashMap<String, Int>()
        val frameDocSets = LinkedHashMap<String, HashSet<Int>>()
        val alnumHits = LinkedHashMap<String, Int>()

        allTexts.forEachIndexed { docIdx, txt ->
            for ((pat, weight) in FRAME_PATTERNS) {
                pat.findAll(txt).forEach { m ->
                    val cand = cleanPersonCandidate(m.groupValues[1]) ?: return@forEach
                    if (pat === SHORT_TITLE_PATTERN && cand[0] !in SURNAMES) return@forEach
                    frameHits[cand] = (frameHits[cand] ?: 0) + weight
                    frameDocSets.getOrPut(cand) { HashSet() }.add(docIdx)
                }
            }
            HONORIFIC_PATTERN.findAll(txt).forEach { m ->
                val cand = cleanHonorificMatch(m.groupValues[1], m.groupValues[2]) ?: return@forEach
                frameHits[cand] = (frameHits[cand] ?: 0) + 2
                frameDocSets.getOrPut(cand) { HashSet() }.add(docIdx)
            }
            if (txt.any { it in 'A'..'Z' }) {
                txt.lineSequence().forEach { line ->
                    if (URL_OR_CODE_RE.containsMatchIn(line)) return@forEach
                    ALNUM_NAME_PATTERN.findAll(line).forEach { m ->
                        val token = m.groupValues[1]
                        if (token.lowercase() in ALNUM_STOP_WORDS || token.all { it.isDigit() }) return@forEach
                        alnumHits[token] = (alnumHits[token] ?: 0) + 1
                    }
                }
            }
        }

        val totalHits = LinkedHashMap<String, Int>()
        val personCandidates = ArrayList<String>()
        frameHits.forEach { (cand, fh) ->
            val fdocs = frameDocSets[cand]?.size ?: 0
            if (!looksLikePersonName(cand, frameChapters = fdocs, frameHits = fh)) return@forEach
            val rh = allTexts.sumOf { t -> countOccurrences(t, cand, isAscii = false) }
            if (rh < 2 && fh < 2) return@forEach
            if (!hasMiddleFunctionCohesion(cand, allTexts, rh)) return@forEach
            totalHits[cand] = rh
            personCandidates.add(cand)
        }

        personCandidates.sortWith(
            compareByDescending<String> { frameDocSets[it]?.size ?: 0 }
                .thenByDescending { frameHits[it] ?: 0 }
                .thenByDescending { totalHits[it] ?: 0 }
                .thenByDescending { it.length }
                .thenBy { it }
        )

        val keptPersons = ArrayList<String>()
        for (cand in personCandidates) {
            val chits = totalHits.getValue(cand)
            val noisyWrapper = keptPersons.any { existing ->
                cand.contains(existing) &&
                    chits <= (totalHits.getValue(existing) * 0.45) &&
                    !hasHonorificSuffix(cand)
            }
            val shiftedFrag = keptPersons.any { existing ->
                existing.length == 3 &&
                    cand.length == 3 &&
                    cand.startsWith(existing.substring(1)) &&
                    chits <= (totalHits.getValue(existing) * 0.45) &&
                    !hasHonorificSuffix(cand)
            }
            if (!noisyWrapper && !shiftedFrag) {
                keptPersons.add(cand)
            }
        }

        alnumHits.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.length }.thenBy { it.key })
            .forEach { (token, cnt) ->
                if (cnt >= 2) {
                    keptPersons.add(token)
                    totalHits[token] = cnt
                }
            }

        val personSet = keptPersons.toSet()

        // 2. Location & Organization extraction
        val locCtxHits = LinkedHashMap<String, Int>()
        val orgCtxHits = LinkedHashMap<String, Int>()
        val locRawCands = LinkedHashSet<String>()
        val orgRawCands = LinkedHashSet<String>()

        for (txt in allTexts) {
            LOC_PATTERN.findAll(txt).forEach { m ->
                val rawGroup = m.groupValues[1]
                val cand = cleanLocOrg(rawGroup, minLen = 3) ?: return@forEach
                locRawCands.add(cand)
                val leftStart = (m.range.first - 4).coerceAtLeast(0)
                val leftEnd = (m.range.first + (rawGroup.length - cand.length).coerceAtLeast(0)).coerceAtMost(txt.length)
                val left = txt.substring(leftStart, leftEnd)
                if (LOC_PREFIX_TRIGGERS.containsMatchIn(left)) {
                    locCtxHits[cand] = (locCtxHits[cand] ?: 0) + 1
                }
            }

            ORG_PATTERN.findAll(txt).forEach { m ->
                val rawGroup = m.groupValues[1]
                val cand = cleanLocOrg(rawGroup, minLen = 3) ?: return@forEach
                val matchEnd = m.range.last + 1
                if (cand.endsWith("派") && matchEnd < txt.length && txt[matchEnd] in PAI_VERB_FOLLOWERS) {
                    return@forEach
                }
                orgRawCands.add(cand)
                val leftStart = (m.range.first - 4).coerceAtLeast(0)
                val leftEnd = (m.range.first + (rawGroup.length - cand.length).coerceAtLeast(0)).coerceAtMost(txt.length)
                val left = txt.substring(leftStart, leftEnd)
                if (ORG_PREFIX_TRIGGERS.containsMatchIn(left)) {
                    orgCtxHits[cand] = (orgCtxHits[cand] ?: 0) + 1
                }
            }

            ORG_CTX_SUFFIX_PATTERN.findAll(txt).forEach { m ->
                val cand = cleanLocOrg(m.groupValues[1], minLen = 3) ?: return@forEach
                val matchEnd = m.range.last + 1
                if (cand.endsWith("派") && matchEnd < txt.length && txt[matchEnd] in PAI_VERB_FOLLOWERS) {
                    return@forEach
                }
                orgRawCands.add(cand)
                orgCtxHits[cand] = (orgCtxHits[cand] ?: 0) + 1
            }
        }

        fun overlapsPerson(cand: String): Boolean {
            return personSet.any { p -> p == cand || (p.length >= 2 && (p in cand || cand in p)) }
        }

        val keptOrgs = ArrayList<String>()
        orgRawCands.sortedWith(compareByDescending<String> { it.length }.thenBy { it }).forEach { cand ->
            if (overlapsPerson(cand)) return@forEach
            val rh = allTexts.sumOf { t -> countOccurrences(t, cand, isAscii = false) }
            if (rh >= 2 || (orgCtxHits[cand] ?: 0) >= 1) {
                keptOrgs.add(cand)
                totalHits[cand] = rh
            }
        }

        val orgSet = keptOrgs.toSet()
        val keptLocs = ArrayList<String>()
        locRawCands.sortedWith(compareByDescending<String> { it.length }.thenBy { it }).forEach { cand ->
            if (cand in orgSet || overlapsPerson(cand)) return@forEach
            val rh = allTexts.sumOf { t -> countOccurrences(t, cand, isAscii = false) }
            if (rh >= 2 || (locCtxHits[cand] ?: 0) >= 1) {
                keptLocs.add(cand)
                totalHits[cand] = rh
            }
        }

        val finalPersons = keptPersons.distinct().sortedWith(compareByDescending<String> { it.length }.thenBy { it })
        val finalOrgs = pruneSubNoise(keptOrgs, totalHits)
        val finalLocs = pruneSubNoise(keptLocs, totalHits)

        val entityToTag = LinkedHashMap<String, V9EntityType>(finalPersons.size + finalOrgs.size + finalLocs.size)
        finalPersons.forEach { entityToTag[it] = V9EntityType.PER }
        finalOrgs.forEach { entityToTag.putIfAbsent(it, V9EntityType.ORG) }
        finalLocs.forEach { entityToTag.putIfAbsent(it, V9EntityType.LOC) }
        return entityToTag
    }

    private fun pruneSubNoise(items: List<String>, totalHits: Map<String, Int>): List<String> {
        val byHits = items.sortedWith(
            compareByDescending<String> { totalHits[it] ?: 0 }
                .thenByDescending { it.length }
                .thenBy { it }
        )
        val kept = ArrayList<String>(byHits.size)
        for (item in byHits) {
            val redundant = kept.any { ex ->
                ex in item &&
                    item.length > ex.length &&
                    (totalHits[item] ?: 0) <= (totalHits[ex] ?: 0) * 0.40
            }
            if (!redundant) kept.add(item)
        }
        return kept.sortedWith(compareByDescending<String> { it.length }.thenBy { it })
    }

    private fun compileReplacer(entityToTag: Map<String, V9EntityType>): Regex? {
        if (entityToTag.isEmpty()) return null
        val ordered = entityToTag.keys.sortedWith(
            compareByDescending<String> { it.length }
                .thenBy { priorityFor(entityToTag.getValue(it)) }
                .thenBy { it }
        )
        val pattern = ordered.joinToString("|") { ent ->
            val escaped = Regex.escape(ent)
            if (ent.all { it.code < 128 }) {
                """(?<![A-Za-z0-9_])$escaped(?![A-Za-z0-9_])"""
            } else {
                escaped
            }
        }
        return Regex(pattern)
    }

    private fun priorityFor(type: V9EntityType): Int {
        return when (type) {
            V9EntityType.PER -> 0
            V9EntityType.ORG -> 1
            V9EntityType.LOC -> 2
        }
    }

    private fun cleanHonorificMatch(prefixRaw: String, suffix: String): String? {
        var p = stripLeftPhrases(prefixRaw.trim(), minRem = 1)
        while (p.length >= 2 && (p[0] in LEAD_TRIM || p[0] in HARD_STOP_CHARS)) {
            p = p.substring(1)
        }
        if (p.isEmpty() || p in GENERIC_TITLE_PREFIXES || p in REALM_PREFIXES) return null
        if (p.length == 1 && p[0] in BAD_SINGLE_HONORIFIC_CHARS) return null
        if (p.any { it in HARD_STOP_CHARS || it in NUMERAL_CHARS }) return null

        if (suffix in STRICT_SURNAME_HONORIFICS) {
            when {
                p.length >= 3 && COMPOUND_SURNAMES.any { p.endsWith(it) } -> {
                    p = COMPOUND_SURNAMES.first { p.endsWith(it) }
                }
                p.length == 2 && hasCompoundSurname(p + suffix[0]) -> Unit
                p[0] in SURNAMES && p.length <= 2 -> Unit
                p.length >= 2 && p.last() in SURNAMES && p.dropLast(1) in GENERIC_TITLE_PREFIXES -> {
                    p = p.takeLast(1)
                }
                p.length >= 2 && p[0] !in SURNAMES -> {
                    var trimmed: String? = null
                    for (i in 1 until p.length) {
                        val sub = p.substring(i)
                        if (sub in GENERIC_TITLE_PREFIXES) continue
                        if ((sub.length in 1..2 && sub[0] in SURNAMES) || COMPOUND_SURNAMES.any { sub.startsWith(it) }) {
                            trimmed = sub
                            break
                        }
                    }
                    p = trimmed ?: return null
                }
                else -> return null
            }
        } else {
            if (p.length > 2 && !COMPOUND_SURNAMES.any { p.startsWith(it) }) {
                p = p.takeLast(2)
            }
            if (p in GENERIC_TITLE_PREFIXES || p in REALM_PREFIXES || p in STOP_WORDS) return null
            if (p.length == 1 && p[0] !in SURNAMES && p[0] !in AFFIX_NAME_CHARS) return null
            if (p.length >= 2 && (p[0].toString() in GENERIC_TITLE_PREFIXES || p.substring(1) in STOP_WORDS)) return null
        }

        val full = p + suffix
        if (p in GENERIC_TITLE_PREFIXES || p in STOP_WORDS) return null
        if (full in STOP_WORDS || full in GENERIC_LOC_ORG_WORDS || isGenericRealmHonorific(full)) return null
        if (GENERIC_TITLE_PREFIXES.any { gp -> gp.length >= 2 && full.startsWith(gp) && gp != p }) return null
        return full
    }

    private fun cleanPersonCandidate(raw: String): String? {
        var s = stripLeftPhrases(raw.trim(), minRem = 2)
        while (s.length >= 2 && s[0] in LEAD_TRIM) {
            if (s.length == 2 && s[0] == '向') break
            if (s.length == 2 && s[0] in SURNAMES && s[0] !in FORCE_LEADING_PREPS) break
            s = s.substring(1)
        }
        while (s.length >= 2 && s.last() in TRAIL_TRIM) {
            if (s.length == 2 && s[0] in SURNAMES && s.last() !in STRICT_TRAIL_CHARS) break
            s = s.substring(0, s.length - 1)
        }
        if (s.length == 4 && s[0] in LEAD_TRIM && !hasCompoundSurname(s) && !hasHonorificSuffix(s)) {
            s = s.substring(1)
        }
        if (s.length !in 2..5) return null
        if (s in STOP_WORDS || s in GENERIC_LOC_ORG_WORDS || s in TRAILING_TWO_CHAR_STOPS) return null
        if (s.last() in PERSON_FORBIDDEN_TAIL_CHARS) return null
        if (isGenericRealmHonorific(s) || isGenericRealmNoun(s)) return null
        if (s.length >= 3 && (s.takeLast(2) in TRAILING_TWO_CHAR_STOPS || s.substring(1) in STOP_WORDS)) return null
        if ("羊头" in s) return null
        if (s.length == 3 && s[1] == s[2]) {
            if (s.substring(1) in ABB_ADVERB_TAILS || s[1] in HARD_STOP_CHARS || s[1] == '何') return null
            if (s[0] !in SURNAMES && s[0] !in AFFIX_NAME_CHARS && !hasHonorificSuffix(s)) return null
        }
        if ('何' in s && (s in QUESTION_HE_WORDS || s[0] != '何')) return null
        if (s.any { it in HARD_STOP_CHARS }) {
            val allowedMid = s.length == 3 &&
                s[0] in SURNAMES &&
                (s[1] in MIDDLE_FUNCTION_CHARS || s[1] in COHESIVE_MIDDLE_FUNCTION_CHARS) &&
                s[2] !in HARD_STOP_CHARS
            if (!allowedMid) return null
        }
        if (s.any { it in NUMERAL_CHARS }) {
            if (s[0] in NUMERAL_CHARS || s.last() in MEASURE_CHARS) return null
            if (!(s.length == 3 && s[0] in SURNAMES)) return null
        }
        return if (s in STOP_WORDS || s.length < 2) null else s
    }

    private fun looksLikePersonName(s: String, frameChapters: Int, frameHits: Int): Boolean {
        if (s.length in 2..3 && s[0] in SURNAMES) return true
        if (s.length in 3..4 && hasCompoundSurname(s)) return true
        if (s.length in 3..5 && hasHonorificSuffix(s)) return true
        if (s.length in 2..4 && s.count { it in TRANSLIT_CHARS } >= maxOf(2, s.length - 1)) return true
        if (s.length == 2 && s[0] in AFFIX_NAME_CHARS && frameHits >= 2) return true
        if (s.length in 2..3 && frameChapters >= 2 && frameHits >= 3) return true
        if (s.length in 2..3 && frameHits >= 4) return true
        return false
    }

    private fun cleanLocOrg(raw: String, minLen: Int = 3): String? {
        var s = raw.trim()
        var cutPos = -1
        for (i in 0..(s.length - minLen)) {
            if (s[i] in LOC_ORG_BREAK_CHARS) {
                cutPos = i
            }
        }
        if (cutPos >= 0) {
            s = s.substring(cutPos + 1)
        }
        s = stripLeftPhrases(s, minRem = 2)
        if (s.length >= 4 && (s[0] == '上' || s[0] == '下')) {
            s = s.substring(1)
        }
        if (s.length !in minLen..7) return null
        if (s.endsWith("世界") || s.endsWith("大海") || s.endsWith("贵族") || s.endsWith("护卫") || s.endsWith("公司")) {
            return null
        }
        if (s.endsWith("国") && s.length >= 3 && s[s.length - 3] in SURNAMES && s[s.length - 2] in PERSON_NAME_COUNTRY_SECOND_CHARS) {
            return null
        }
        if (s.length >= 4 && MIL_TITLE_PREFIXES.any { s.startsWith(it) }) {
            return null
        }
        if (s in GENERIC_LOC_ORG_WORDS || s in STOP_WORDS || isGenericRealmNoun(s)) return null
        if (s.any { it in LOC_ORG_HARD_CHARS || it in NUMERAL_CHARS }) return null
        if (GENERIC_LOC_ORG_PREFIX_FRAGMENTS.any { s.startsWith(it) }) return null
        if (s.length == 3 && s[0] in GENERIC_LOC_3_FIRST_CHARS) return null
        return s
    }

    private fun stripLeftPhrases(raw: String, minRem: Int): String {
        var s = raw
        var changed = true
        while (changed && s.length > minRem) {
            changed = false
            for (pref in LEFT_PHRASE_TRIMMERS) {
                if (s.startsWith(pref) && s.length - pref.length >= minRem) {
                    s = s.substring(pref.length)
                    changed = true
                    break
                }
            }
        }
        return s
    }

    private fun hasMiddleFunctionCohesion(candidate: String, texts: List<String>, totalHits: Int): Boolean {
        if (!requiresMiddleCohesion(candidate)) return true
        if (totalHits < 2) return false
        val xy = candidate.substring(0, 2)
        val yz = candidate.substring(1)
        var cjkBeforeYz = 0
        var cjkAfterXy = 0
        for (txt in texts) {
            var pos = 1
            while (true) {
                val idx = txt.indexOf(yz, pos)
                if (idx < 0) break
                if (isCjk(txt[idx - 1])) cjkBeforeYz += 1
                pos = idx + 1
            }
            pos = 0
            val maxStart = txt.length - 3
            while (pos <= maxStart) {
                val idx = txt.indexOf(xy, pos)
                if (idx < 0 || idx > maxStart) break
                if (isCjk(txt[idx + 2])) cjkAfterXy += 1
                pos = idx + 1
            }
        }
        if (cjkBeforeYz < totalHits || cjkAfterXy < totalHits) return false
        return (totalHits.toDouble() / cjkBeforeYz.toDouble()) >= 0.60 &&
            (totalHits.toDouble() / cjkAfterXy.toDouble()) >= 0.60
    }

    private fun requiresMiddleCohesion(s: String): Boolean {
        return s.length == 3 &&
            s[0] in SURNAMES &&
            s[1] in COHESIVE_MIDDLE_FUNCTION_CHARS &&
            s[2] !in HARD_STOP_CHARS
    }

    private fun countOccurrences(text: String, needle: String, isAscii: Boolean): Int {
        if (needle.isEmpty() || text.length < needle.length) return 0
        var count = 0
        var start = 0
        val nlen = needle.length
        val tlen = text.length
        while (true) {
            val idx = text.indexOf(needle, start)
            if (idx < 0) break
            val end = idx + nlen
            if (!isAscii) {
                count += 1
                start = end
            } else {
                val leftOk = idx == 0 || !isAsciiAlnumOrUnderscore(text[idx - 1])
                val rightOk = end == tlen || !isAsciiAlnumOrUnderscore(text[end])
                if (leftOk && rightOk) count += 1
                start = end
            }
        }
        return count
    }

    private fun hasCompoundSurname(s: String): Boolean = s.length >= 3 && COMPOUND_SURNAMES.any { s.startsWith(it) }

    private fun hasHonorificSuffix(s: String): Boolean = s.length >= 3 && HONORIFIC_SUFFIXES.any { s.endsWith(it) }

    private fun isGenericRealmNoun(s: String): Boolean {
        if (s in REALM_PREFIXES) return true
        return s.length >= 3 && s.last() in REALM_UNIT_CHARS && s.dropLast(1) in REALM_PREFIXES
    }

    private fun isGenericRealmHonorific(s: String): Boolean {
        if (s in STOP_WORDS || s.length < 3) return false
        for (suf in HONORIFIC_SUFFIXES) {
            if (s.endsWith(suf)) {
                val prefix = s.removeSuffix(suf)
                if (prefix in REALM_PREFIXES) return true
                if (prefix.length >= 2 && (prefix.last() == '期' || prefix.last() == '境') &&
                    prefix.dropLast(1) in REALM_PREFIXES
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun splitParagraphs(text: String): List<String> {
        return text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    }

    private fun isReservedSlotToken(s: String): Boolean {
        return s == "[ENT_PER]" || s == "[ENT_LOC]" || s == "[ENT_ORG]"
    }

    private fun isCjk(ch: Char): Boolean = ch in '\u4e00'..'\u9fff'

    private fun isAsciiAlnumOrUnderscore(ch: Char): Boolean {
        return ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_'
    }

    companion object {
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
            '刘', '景', '詹', '束', '龙', '叶', '幸', '司', '韶', '郜', '黎', '薄', '印', '宿', '白',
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
            '凯', '蒂', '戴', '密', '逊', '沃', '贝', '爱', '瑟', '琳'
        )
        private val AFFIX_NAME_CHARS = setOf('老', '小', '阿')

        private val HONORIFIC_SUFFIXES = listOf(
            "道人", "真人", "真君", "仙子", "仙师", "老祖", "老怪", "大夫", "博士", "教授", "先生", "小姐",
            "公子", "郡主", "王爷", "公主", "将军", "队长", "师兄", "师姐", "师弟", "师妹", "师叔", "师伯",
            "长老", "掌门", "宗主", "门主", "殿主", "阁主", "谷主", "峰主", "盟主", "族长", "家主", "少主",
            "夫人", "老爷", "少爷", "姑娘", "掌柜", "护法", "院长", "大师", "大人", "道友", "前辈", "陛下",
            "殿下", "总裁", "经理", "警官", "医生", "局长", "校长", "老师", "记者"
        )
        private val STRICT_SURNAME_HONORIFICS = setOf(
            "博士", "教授", "先生", "小姐", "公子", "郡主", "王爷", "公主", "将军", "队长", "夫人", "老爷",
            "少爷", "姑娘", "院长", "大人", "总裁", "经理", "警官", "医生", "局长", "校长", "老师", "记者",
            "大夫", "老祖", "大师", "前辈", "掌柜"
        )
        private val SHORT_TITLE_SURNAME_SUFFIXES = listOf("总", "董", "哥", "姐", "叔", "伯", "姨", "爷")

        private val GENERIC_TITLE_PREFIXES = setOf(
            "大", "二", "三", "四", "五", "六", "七", "八", "九", "十", "老", "小", "男", "女", "众", "各",
            "本", "贵", "此", "那", "这", "某", "该", "内", "外", "前", "新", "好", "坏", "臭", "死", "傻",
            "笨", "副", "首", "正", "黑衣", "白衣", "灰衣", "红衣", "青衣", "绿衣", "黄衣", "紫衣", "蓝衣",
            "亲传", "核心", "外门", "内门", "太上", "执法", "传功", "首席", "代理", "各位", "诸位", "那位",
            "这位", "某个", "一个", "两名", "三名", "年轻", "年长", "中年", "老年", "青年", "少年", "少女",
            "实习", "主治", "主任", "主刀", "资深", "年资", "优秀", "普通", "专业", "专职", "兼职", "荣誉",
            "名誉", "随行", "贴身", "物理", "化学", "数学", "生物", "历史", "文学", "外科", "内科", "儿科",
            "骨科", "眼科", "牙科", "妇科", "精神", "心理", "中学", "小学", "大学", "高中", "初中", "国公",
            "世子", "安国", "皇室", "大佐", "少佐", "中佐", "大将", "中将", "少将", "上校", "中校", "少校",
            "大校", "上尉", "中尉", "少尉", "总", "副总", "常务", "执行", "高级", "中级", "初级", "特级",
            "一等", "二等", "三等", "帝国", "王国", "朝廷", "国家", "当地", "本地", "外地", "外国", "中国",
            "日本", "美国", "英国", "副团长", "副连长", "副营长", "副师长", "副旅长", "副军长", "副司令",
            "同派系", "派系", "会见", "圣子", "太子", "皇子"
        )
        private val REALM_PREFIXES = setOf(
            "炼气", "筑基", "结丹", "金丹", "元婴", "化神", "炼虚", "合体", "大乘", "渡劫", "先天", "宗师",
            "武圣", "天仙", "真仙", "金仙", "太乙", "大罗", "混元", "斗皇", "斗宗", "斗尊", "斗圣", "斗帝",
            "魂尊", "魂宗", "魂王", "魂帝", "魂圣", "灵境", "真境", "神境", "圣境", "仙境"
        )
        private val REALM_UNIT_CHARS = setOf('期', '境', '层', '重', '阶')

        private val LEFT_PHRASE_TRIMMERS = listOf(
            "多亏", "多谢", "感谢", "麻烦", "请问", "打扰", "拜托", "有劳", "辛苦", "已经", "曾经", "刚才",
            "刚刚", "正在", "将要", "就要", "随后", "随即", "接着", "然后", "最后", "终于", "其实", "原来",
            "结果", "居然", "竟然", "果然", "确实", "实在", "真的", "简直", "几乎", "完全", "彻底", "根本",
            "一直", "总是", "经常", "偶尔", "突然", "忽然", "顿时", "立刻", "马上", "连忙", "急忙", "赶紧",
            "不由", "不禁", "微微", "轻轻", "缓缓", "慢慢", "悄悄", "偷偷", "静静", "默默", "似乎", "仿佛",
            "好像", "大概", "或许", "也许", "应该", "必须", "一定", "肯定", "当然", "自然", "不过", "但是",
            "然而", "虽然", "因为", "所以", "如果", "要是", "假如", "哪怕", "就算", "既然", "只要", "只有",
            "无论", "不管", "而且", "并且", "甚至", "或者", "还是", "只是", "不是", "没有", "不会", "不能",
            "不用", "不必", "不知", "除了", "包括", "以及", "关于", "对于", "至于", "由于", "为了", "按照",
            "根据", "通过", "经过", "随着", "沿着", "顺着", "对着", "朝着", "向着", "望着", "看着", "盯着",
            "听着", "想着", "带着", "领着", "陪着", "跟着", "拉着", "扶着", "上见", "下见", "只见", "却见",
            "忽见", "遥见", "远见", "却是", "正是", "乃是", "竟是", "也是", "都是", "就是"
        )

        private val LEAD_TRIM = setOf(
            '对', '向', '朝', '冲', '见', '听', '让', '把', '被', '连', '跟', '和', '与', '而', '但', '却', '若',
            '在', '从', '按', '照', '这', '那', '是', '都', '就', '又', '还', '很', '更', '最', '只', '才', '便',
            '已', '将', '正', '可', '能', '非', '不', '也', '我', '你', '他', '她', '它', '其', '此', '谁', '某',
            '一', '给', '帮', '替', '陪', '问', '叫', '唤', '喊', '看', '望', '盯', '到', '识', '认', '找', '等',
            '离', '走', '回', '进', '出', '坐', '站', '拉', '扶', '拍', '边', '说', '请', '象', '像', '带', '要',
            '谢', '亏'
        )
        private val FORCE_LEADING_PREPS = setOf(
            '对', '从', '在', '把', '被', '让', '给', '跟', '和', '与', '而', '但', '却', '若', '按', '照',
            '这', '那', '是', '都', '就', '又', '还', '很', '更', '最', '只', '才', '便', '已', '将', '正',
            '可', '能', '非', '不', '也', '我', '你', '他', '她', '它', '其', '此', '谁', '某', '一', '共',
            '见', '听', '连', '替', '陪', '问', '叫', '唤', '喊', '看', '望', '盯', '朝', '冲', '到', '识',
            '认', '找', '等', '离', '走', '回', '进', '出', '坐', '站', '拉', '扶', '拍', '边', '请', '象',
            '像', '带', '要', '谢', '亏'
        )
        private val TRAIL_TRIM = setOf(
            '的', '了', '着', '过', '们', '也', '都', '在', '又', '就', '还', '才', '便', '却', '则', '之',
            '知', '说', '道', '问', '笑', '看', '听', '想', '轻', '缓', '急', '突', '忽', '手', '心', '眼',
            '脸', '眉', '口', '身', '中', '里', '上', '下', '前', '后', '旁', '边', '一', '不', '太', '正',
            '地', '得', '将', '反', '禀', '喝', '叹'
        )
        private val STRICT_TRAIL_CHARS = setOf(
            '的', '了', '着', '过', '们', '也', '都', '在', '又', '就', '还', '才', '便', '却', '则', '之',
            '知', '说', '道', '问', '笑', '看', '听', '想', '不', '一', '将', '反', '禀', '喝', '叹', '地',
            '得', '然', '而'
        )
        private val HARD_STOP_CHARS = setOf(
            '的', '了', '着', '过', '是', '在', '有', '和', '与', '及', '或', '也', '都', '就', '还', '又',
            '很', '更', '最', '这', '那', '哪', '个', '些', '么', '吗', '呢', '啊', '吧', '把', '被', '从',
            '对', '为', '以', '而', '但', '却', '所', '其', '谁', '不', '我', '你', '他', '她', '它', '两',
            '几', '半', '每', '各', '怎', '到'
        )
        private val PERSON_FORBIDDEN_TAIL_CHARS = setOf('区', '市', '县', '镇', '村', '省', '厅', '局', '署', '司', '禀', '喝', '叹', '步', '拳', '掌', '诀', '峪')
        private val NUMERAL_CHARS = setOf('零', '〇', '一', '二', '三', '四', '五', '六', '七', '八', '九', '十', '百', '千', '万', '亿')
        private val MEASURE_CHARS = setOf('个', '人', '名', '位', '道', '声', '次', '步', '天', '年', '日', '月', '时', '分', '秒', '种', '件', '把', '条', '张', '座', '间', '片', '层', '重', '卷', '章', '回', '节', '岁', '斤', '尺', '丈', '里', '米')
        private val MIDDLE_FUNCTION_CHARS = setOf('之', '以', '亦', '若', '如')
        private val COHESIVE_MIDDLE_FUNCTION_CHARS = setOf('不', '为', '其', '中', '从', '与', '和', '有')
        private val BAD_SINGLE_HONORIFIC_CHARS = setOf('位', '名', '个', '请', '找', '待', '听', '免', '家', '比', '大', '老', '小', '上', '下', '前', '后', '男', '女', '左', '右', '同', '常', '由')
        private val PAI_VERB_FOLLOWERS = setOf('人', '去', '来', '出', '遣', '往', '兵', '驻')
        private val PERSON_NAME_COUNTRY_SECOND_CHARS = setOf('志', '建', '卫', '振', '保', '忠', '荣', '庆', '富', '文', '武', '成', '安', '康', '德', '明', '光', '华', '俊', '杰', '强', '伟', '勇', '军', '民', '海', '山')
        private val MIL_TITLE_PREFIXES = listOf("副团长", "副连长", "副营长", "副师长", "团长", "连长", "营长")
        private val GENERIC_LOC_3_FIRST_CHARS = setOf('大', '小', '老', '新', '某', '本', '该', '贵', '各', '前', '后', '内', '外', '满', '全', '半', '上', '下')

        private val QUESTION_HE_WORDS = setOf(
            "如何", "为何", "几何", "任何", "奈何", "缘何", "因何", "作何", "是何", "有何", "无何",
            "何人", "何事", "何时", "何处", "何必", "何故", "何苦", "何尝", "何况", "何止", "何等",
            "何方", "何须", "何不", "何曾", "何其", "何物", "何去", "何来", "何在", "何用", "何干",
            "何谓", "何解", "何从", "何堪", "何足", "何异", "何妨", "何至于", "何以"
        )
        private val ABB_ADVERB_TAILS = setOf(
            "巴巴", "睁睁", "狠狠", "翼翼", "诺诺", "洋洋", "哈哈", "丽丽", "慢慢", "默默", "大大",
            "悄悄", "茫茫", "漆漆", "冰冰", "眯眯", "吞吞", "匆匆", "甸甸", "腾腾", "冲冲", "森森",
            "沉沉", "昏昏", "幽幽", "惶惶", "凄凄", "惨惨", "凛凛", "刷刷", "呵呵", "嘿嘿", "嘻嘻",
            "彤彤", "溜溜", "滋滋", "咧咧"
        )
        private val TRAILING_TWO_CHAR_STOPS = setOf(
            "自己", "众人", "对方", "平静", "沉默", "点头", "摇头", "起身", "转身", "开口", "说道", "问道",
            "笑道", "冷笑", "苦笑", "微笑", "轻笑", "大笑", "低声", "轻声", "沉声", "大声", "失声", "仰头",
            "警惕", "坚定", "暗暗", "连忙", "急忙", "赶紧", "惊讶", "震惊", "疑惑", "诧异", "转头", "扭头",
            "回头", "抬头", "低头", "如此", "自主", "耐烦", "思议", "顿时", "立刻", "马上", "不由", "不禁",
            "微微", "轻轻", "缓缓", "慢慢", "悄悄", "默默", "认真", "头疼", "介绍", "固执", "激动", "叹息",
            "发狠", "乖巧", "颔首", "仔细", "谨慎", "冷静", "淡定", "满意", "满足", "得意", "尴尬", "无奈",
            "犹豫", "思索", "沉吟", "苦涩", "悲伤", "愤怒", "欢喜", "高兴", "兴奋", "严厉"
        )

        private val STOP_WORDS = setOf(
            "自己", "众人", "对方", "两人", "二人", "三人", "几人", "此人", "那人", "这人", "有人", "无人",
            "大家", "别人", "他人", "旁人", "外人", "来人", "敌人", "对手", "他们", "她们", "我们", "你们",
            "它们", "咱们", "彼此", "各自", "双方", "什么", "怎么", "如何", "为何", "哪里", "那里", "这里",
            "这边", "那边", "此时", "此刻", "当时", "如今", "现在", "以后", "以前", "之后", "之前", "刚才",
            "刚刚", "随后", "随即", "接着", "然后", "最后", "终于", "其实", "原来", "结果", "反正", "毕竟",
            "不过", "但是", "然而", "虽然", "因为", "所以", "如果", "要是", "假如", "哪怕", "就算", "既然",
            "只要", "只有", "无论", "不管", "而且", "并且", "甚至", "或者", "还是", "只是", "不是", "没有",
            "不会", "不能", "不用", "不必", "不知", "明白", "清楚", "觉得", "感觉", "以为", "认为", "似乎",
            "仿佛", "好像", "大概", "或许", "也许", "应该", "必须", "一定", "肯定", "当然", "自然", "果然",
            "确实", "实在", "真的", "居然", "竟然", "简直", "几乎", "完全", "彻底", "根本", "已经", "曾经",
            "一直", "总是", "经常", "偶尔", "突然", "忽然", "顿时", "立刻", "马上", "连忙", "急忙", "赶紧",
            "不由", "不禁", "微微", "轻轻", "缓缓", "慢慢", "悄悄", "偷偷", "静静", "默默", "紧紧", "死死",
            "狠狠", "直直", "深深", "淡淡", "冷冷", "低声", "轻声", "沉声", "大声", "小声", "高声", "悄声",
            "恭声", "齐声", "冷声", "朗声", "厉声", "嘶声", "柔声", "哑声", "轻笑", "微笑", "苦笑", "冷笑",
            "大笑", "摇头", "点头", "沉默", "开口", "说话", "回答", "问道", "说道", "起身", "转身", "抬头",
            "低头", "片刻", "良久", "半晌", "许久", "瞬间", "刹那", "同时", "一边", "一面", "重新", "再次",
            "继续", "开始", "结束", "停止", "少年", "少女", "青年", "中年", "老者", "老人", "老头", "老汉",
            "老妇", "男子", "女子", "男人", "女人", "汉子", "大汉", "孩童", "孩子", "小孩", "妇人", "丫头",
            "小子", "家伙", "东西", "人物", "存在", "身影", "背影", "人影", "黑影", "师兄", "师姐", "师弟",
            "师妹", "师娘", "师父", "师尊", "师傅", "师叔", "师伯", "师祖", "徒弟", "弟子", "长老", "掌门",
            "宗主", "门主", "阁主", "殿主", "峰主", "谷主", "观主", "族长", "家主", "少主", "圣女", "圣子",
            "仙子", "仙师", "道长", "道人", "真人", "真君", "散修", "修士", "魔修", "妖修", "前辈", "晚辈",
            "道友", "兄台", "公子", "小姐", "姑娘", "夫人", "老爷", "大人", "少爷", "殿下", "陛下", "皇帝",
            "太后", "皇后", "王爷", "世子", "郡主", "公主", "将军", "统领", "士兵", "侍卫", "护卫", "丫鬟",
            "婢女", "奴才", "太监", "大夫", "郎中", "先生", "老板", "掌柜", "伙计", "小二", "客人", "宾客",
            "村民", "百姓", "书生", "秀才", "和尚", "捕快", "官差", "官员", "医生", "护士", "病人", "警察",
            "警官", "队长", "副队", "队员", "局长", "老师", "教授", "博士", "院长", "校长", "学生", "同学",
            "同事", "经理", "总裁", "秘书", "司机", "保镖", "保安", "记者", "父亲", "母亲", "爸爸", "妈妈",
            "爹爹", "娘亲", "爷爷", "奶奶", "叔叔", "阿姨", "伯伯", "婶婶", "大叔", "小叔", "大伯", "二叔",
            "小姨", "大姨", "哥哥", "姐姐", "弟弟", "妹妹", "大哥", "二哥", "三哥", "大姐", "小妹", "兄弟",
            "姐妹", "儿子", "女儿", "丈夫", "妻子", "老婆", "老公", "朋友", "好友", "家人", "母女", "父子",
            "夫妻", "夫妇", "兄妹", "姐弟", "护法", "代表", "全身", "浑身", "满身", "周身", "金色", "银色",
            "白色", "黑色", "红色", "蓝色", "绿色", "紫色", "黄色", "青色", "灰色", "血色", "暗色", "脸色",
            "面色", "神色", "神情", "表情", "颜色", "厉害", "远方", "前方", "后方", "上方", "下方", "东方",
            "西方", "南方", "北方", "沙发", "茶几", "白痴", "笨蛋", "混蛋", "蠢货", "废物", "垃圾", "傻瓜",
            "微冷", "微寒", "微暖", "微红", "微白", "微沉", "微眯", "微动", "微变", "微皱", "遵命", "领命",
            "得令", "告辞", "失礼", "多谢", "承让", "不敢", "见谅", "抱歉", "打扰", "保重", "明月", "烈日",
            "骄阳", "星辰", "苍穹", "大地", "天空", "云层", "乌云", "出口", "入口", "门口", "窗口", "路口",
            "心中", "心里", "内心", "脑海", "意识", "目光", "眼神", "视线", "眉头", "嘴角", "声音", "嗓音",
            "语气", "话语", "话音", "气息", "气势", "灵气", "灵力", "真气", "真元", "修为", "境界", "实力",
            "力量", "光芒", "剑光", "刀光", "火焰", "身体", "身躯", "身子", "双手", "右手", "左手", "手指",
            "拳头", "手掌", "肩膀", "胸口", "后背", "脑袋", "头发", "眼睛", "双眸", "瞳孔", "脸上", "面上",
            "头上", "手中", "手里", "怀里", "怀中", "身上", "脚下", "面前", "眼前", "身后", "身旁", "身边",
            "旁边", "耳边", "周围", "四周", "远处", "近处", "空中", "半空", "天上", "地下", "地上", "地面",
            "房间", "屋里", "屋外", "门外", "门内", "窗外", "院子", "大厅", "大殿", "山洞", "洞府", "森林",
            "树林", "山谷", "山峰", "后山", "前山", "江湖", "天下", "世界", "天地", "人间", "空间", "时间",
            "时候", "地方", "位置", "方向", "距离", "速度", "动作", "样子", "模样", "事情", "问题", "情况",
            "消息", "线索", "秘密", "计划", "办法", "方法", "机会", "原因", "理由", "目的", "代价", "好处",
            "危险", "麻烦", "宝物", "法宝", "武器", "丹药", "灵石", "药材", "秘籍", "功法", "神通", "法术",
            "阵法", "符箓", "飞剑", "长剑", "衣服", "衣袖", "长袍", "桌子", "椅子", "床上", "茶杯", "手机",
            "电脑", "汽车", "脚步", "呼吸", "心跳", "空气", "阳光", "月光", "星光", "灯光", "夜色", "雨水",
            "风声", "雷声", "天气", "今天", "明天", "昨天", "今夜", "今晚", "晚上", "深夜", "清晨", "黄昏",
            "白天", "夜晚", "不错", "很好", "没事", "不好", "不行", "可以", "是的", "好的", "谢谢", "请问",
            "放心", "小心", "别动", "住手", "站住", "闭嘴", "快走", "快跑", "救命", "一旁", "一起", "一同",
            "一道", "一直", "一样", "一般", "一切", "所有", "全部", "整个", "半个", "几个", "多个", "两个",
            "三个", "唯一", "第一", "第二", "第三", "略作", "稍作", "思考", "犹豫", "思索", "沉吟", "喃喃",
            "自语", "暗暗", "顺便", "随便", "难怪", "幸好", "还好", "可惜", "真是", "倒是", "干脆", "索性",
            "勉强", "故意", "特意", "专门", "顺手", "随手", "亲手", "亲自", "单独", "独自", "互相", "相互",
            "人类", "地球", "宇宙", "太阳", "文明", "历史", "科学", "物理", "研究", "实验", "系统", "数据",
            "信息", "信号", "网络", "程序", "软件", "公司", "政府", "国家", "社会", "组织", "机构", "军方",
            "基地", "中心", "部门", "单位", "会议", "报告", "文件", "资料", "任务", "行动", "工作", "生活",
            "生命", "死亡", "未来", "过去", "真相", "事实", "现实", "梦想", "希望", "恐惧", "愤怒", "惊讶",
            "震惊", "疑惑", "困惑", "好奇", "兴奋", "紧张", "担心", "害怕", "无奈", "失望", "满意", "满足",
            "高兴", "开心", "难过", "伤心", "痛苦", "平静", "冷静", "严肃", "认真", "仔细", "简单", "复杂",
            "普通", "特殊", "奇怪", "诡异", "神秘", "可怕", "恐怖", "强大", "弱小", "重要", "关键", "主要",
            "基本", "正常", "异常", "明显", "模糊", "巨大", "微小", "漫长", "短暂", "年轻", "年老", "熟悉",
            "陌生", "安全", "自由", "命运", "意义", "价值", "关系", "影响", "变化", "发展", "过程", "状态",
            "程度", "范围", "条件", "环境", "气氛", "道门", "仙门", "宗门", "魔门", "正道", "魔道", "妖族",
            "人族", "魔族", "鬼族", "龙族", "武者", "凡人", "序列", "非凡", "神明", "天使", "恶魔", "怪物",
            "老道", "贫道", "在下", "老夫", "老朽", "本座", "本尊", "本王", "本官", "本宫", "小人", "奴婢",
            "属下", "卑职", "阁下", "诸位", "各位", "列位", "众位", "二位", "三位", "几名", "数名", "多名",
            "一名", "两名", "三名", "那名", "这名", "那个", "这个", "那些", "这些", "某种", "那种", "这种",
            "任何", "其他", "其余", "另外", "左右", "上下", "前后", "内外", "东西", "南北", "知道", "笑着",
            "说着", "看着", "听着", "想着", "安抚", "安慰", "安定", "平安", "平常", "平稳", "平时", "常见",
            "常人", "从来", "公平", "公正", "公开", "高大", "高低", "高亮", "光明", "光亮", "光滑", "白光",
            "金光", "红光", "青光", "黑光", "冷光", "寒光", "古怪", "古老", "古代", "温和", "温柔", "温暖",
            "寒冷", "冰冷", "冷漠", "冷淡", "江山", "山林", "花草", "木头", "石头", "黄金", "白银", "金钱",
            "文雅", "文章", "文字", "武功", "武力", "武艺", "马车", "马上", "龙吟", "风云", "风雨", "风雪",
            "雷电", "雷霆", "蓝天", "白云", "青山", "绿水", "万里", "千里", "百年", "十年", "千年", "万年",
            "皇上", "丞相", "太傅", "尚书", "侍郎", "知府", "县令", "巡抚", "钦差", "总督", "国师", "太子",
            "皇子", "娘娘", "贵妃", "嫔妃", "王妃", "夫君", "相公", "祖母", "祖父", "外公", "外婆", "表哥",
            "表姐", "表妹", "表弟", "嫂子", "姐夫", "妹夫", "姑姑", "姑父", "舅舅", "舅妈", "岳父", "岳母",
            "婆婆", "公公", "宿主", "玩家", "主播", "裁判", "教练", "解说", "粉丝", "网友", "舰长", "船长",
            "副官", "参谋", "司令", "团长", "营长", "连长", "排长", "班长", "首长", "长官", "元帅", "教官",
            "神父", "主教", "牧师", "骑士", "法师", "巫师", "爵士", "伯爵", "公爵", "侯爵", "子爵", "男爵",
            "村长", "药师", "卫兵", "石像", "失声", "宣纸", "爸妈", "父母", "家长", "成功", "失败", "解释",
            "家庙", "坚定", "老实", "哈哈", "呵呵", "嘿嘿", "平日", "后面", "前面", "里面", "外面", "包里",
            "警惕", "冷汗", "束缚", "仰头", "货郎", "家里", "房里", "安静", "起来", "闻言", "老大", "发现",
            "直接", "小小", "下去", "下来", "后来", "干净", "吩咐", "双眼", "方面", "游戏", "安排", "大叫",
            "高手", "上来", "房门", "家族", "相信", "相比", "小厮", "毕业", "转头", "悠悠", "小鬼", "管事",
            "应付", "解决", "试探", "成员", "经脉", "经商", "古墓", "水面", "后退", "大吃", "没错", "干嘛",
            "房子", "武林", "高明", "大喝", "大喜", "路边", "前走", "当即", "重重", "淡定", "家中", "包裹",
            "高高", "甘心", "恭敬", "时刻", "庞大", "诧异", "焦急", "后者", "大怒", "双目", "大门", "包围",
            "感慨", "说罢", "阴阳", "强硬", "阴气", "扭头", "石板", "如此", "元素", "传音", "风暴", "提醒",
            "势力", "凌厉", "张口", "强行", "斟酌", "时机", "轰隆", "闻声", "沙哑", "封印", "心路", "钱袋",
            "枯骨", "金身", "女士", "房东", "上去", "大骂", "郑重", "冷不防", "冷不丁", "殷勤", "谨慎",
            "庄丁", "高声", "大白天", "牧羊犬", "大咧咧", "副院长", "实习生", "大吼", "后视镜", "双眼睛",
            "双手剑", "屠龙刀", "山羊胡", "山羊头", "父王", "母后", "母妃", "皇兄", "皇姐", "皇弟", "皇妹",
            "明眸", "大宝贝", "少林派", "圣子", "太子", "皇子", "世子", "掌门人", "副掌院", "少年人",
            "中年人", "老年人", "年轻人", "小姑娘", "大姑娘", "老夫人", "大夫人", "二夫人", "大少爷",
            "大小姐", "二小姐", "二少爷", "老太爷", "老太太", "教书先生", "黑衣人", "白衣人", "中年男子",
            "青年男子", "白衣女子", "黑衣男子", "灰衣老者", "绿衣少女", "大师兄", "二师兄", "三师兄",
            "小师弟", "小师妹", "大师姐", "二师姐", "掌门师兄", "精神病", "精神病院", "老天爷", "老天",
            "上天", "阎王", "鬼魂", "男老师", "女老师", "老前辈", "老先生", "老大人", "老太婆", "老家伙",
            "小家伙"
        ) + QUESTION_HE_WORDS

        private val ALNUM_STOP_WORDS = setOf(
            "http", "https", "www", "com", "net", "org", "cn", "html", "htm", "php", "jsp", "asp",
            "script", "function", "var", "let", "const", "return", "null", "true", "false", "undefined",
            "nbsp", "amp", "quot", "div", "span", "href", "src", "onclick", "document", "window", "vip",
            "svip", "app", "ok", "ps", "id", "qq", "pk", "hp", "mp", "xp", "exp", "lv", "npc", "boss",
            "bgm", "cg", "op", "ed", "tv", "pc", "usb", "cpu", "led", "wifi", "ai", "vr", "ar", "ui",
            "ux", "api", "sdk", "url", "ios", "mac", "win", "pdf", "txt", "jpg", "png", "gif", "mp3",
            "mp4", "kg", "km", "cm", "mm", "dm", "mg", "ml", "hz", "khz", "mhz", "ghz", "mb", "gb",
            "kb", "tb", "ms", "am", "pm", "fps", "dpi", "mvp", "ssr", "sr", "ur", "pvp", "pve", "max",
            "min", "no", "btw", "etc", "vs", "iq", "eq", "dna", "rna", "atm", "ceo", "cto", "cfo", "coo",
            "hr", "pr", "it", "ktv", "mv", "cd", "dvd", "gps", "cctv", "nba", "cba", "lol", "rpg",
            "mmorpg", "slg", "moba", "ent", "per", "loc", "org", "the", "and", "for", "are", "but",
            "not", "you", "with", "this", "that", "from", "have", "one", "all", "what", "when", "where",
            "who", "why", "how", "yes", "she", "her", "his", "him", "its", "our", "out", "off", "way",
            "man", "day", "get", "got", "can", "will", "just", "like", "time", "know", "take", "see",
            "come", "over", "back", "only", "into", "your", "than", "then", "them", "some", "more",
            "very", "good", "well", "love", "life", "best", "last", "long", "make", "much", "most",
            "even", "also", "such", "here", "need", "want", "say", "said", "told", "look", "down",
            "chapter", "page", "index", "loading", "error", "alert", "console", "log", "push",
            "ii", "iii", "iv", "vi", "vii", "viii", "ix", "xi", "xii", "xx"
        )

        private val GENERIC_LOC_ORG_WORDS = setOf(
            "宗门", "山门", "仙门", "魔门", "道门", "大门", "房门", "后门", "前门", "城门", "石门", "木门",
            "铁门", "出门", "进门", "开门", "关门", "上门", "敲门", "守门", "衙门", "脑门", "命门", "法门",
            "玄门", "佛门", "名门", "寒门", "豪门", "旁门", "偏门", "暗门", "侧门", "正门", "同门", "师门",
            "内门", "外门", "入门", "部门", "窍门", "专门", "他们", "我们", "你们", "人们", "山谷", "山峰",
            "山村", "小镇", "村庄", "城市", "城镇", "大殿", "偏殿", "宫殿", "正殿", "主殿", "宝殿", "神殿",
            "佛殿", "金殿", "皇殿", "王殿", "内殿", "外殿", "后殿", "前殿", "书院", "学院", "医院", "法院",
            "院子", "前院", "后院", "庭院", "小院", "大院", "别院", "外院", "内院", "东院", "西院", "南院",
            "北院", "住院", "出院", "入院", "房间", "府邸", "洞府", "官府", "王府", "政府", "基地", "协会",
            "社会", "公司", "小山", "大山", "高山", "荒山", "深山", "青山", "后山", "前山", "半山", "悬崖",
            "山崖", "深渊", "海岛", "小岛", "国家", "全国", "王国", "帝国", "王朝", "皇朝", "朝廷", "外国",
            "出国", "回国", "建国", "灭国", "亡国", "叛国", "爱国", "天国", "中国", "美国", "英国", "法国",
            "德国", "日本", "韩国", "俄国", "家族", "宗族", "氏族", "世家", "人族", "妖族", "魔族", "鬼族",
            "龙族", "族群", "民族", "大家", "人家", "家里", "家中", "家人", "回家", "世界", "天下", "人间",
            "天地", "地方", "空间", "时间", "时候", "县城", "省城", "京城", "皇城", "王城", "都城", "古城",
            "大城", "小城", "内城", "外城", "主城", "边城", "满城", "全城", "出城", "进城", "入城", "回城",
            "攻城", "守城", "破城", "围城", "屠城", "倾城", "连城", "同城", "本城", "老城", "新城", "大海",
            "湖水", "河水", "江水", "海岸", "海面", "湖面", "河面", "海底", "山顶", "山腰", "山脚", "山下",
            "山上", "山林", "森林", "树林", "大道", "街道", "小道", "道路", "大街", "小街", "老街", "长街",
            "满街", "上街", "逛街", "过街", "广场", "市场", "商场", "集团", "银行", "学校", "校园", "教室",
            "班级", "部队", "军队", "士兵", "大会", "误会", "体会", "领会", "理会", "聚会", "约会", "宴会",
            "盛会", "商会", "工会", "教会", "公会", "帮会", "盟会", "法会", "学会", "晚会", "舞会", "不会",
            "就会", "也会", "还会", "才会", "一会", "开会", "散会", "委员会", "研究院", "科学院", "研究所",
            "实验室", "办公室", "会议室", "公安局", "派出所", "司令部", "精神病院", "幼儿园", "火车站",
            "飞机场", "电视台", "俱乐部", "大局", "全局", "结局", "僵局", "残局", "破局", "布局", "出局",
            "入局", "终局", "上司", "官司", "侍卫", "护卫", "守卫", "保卫", "防卫", "自卫", "门卫", "警卫",
            "前卫", "后卫", "中卫", "暗卫", "影卫", "大楼", "高楼", "酒楼", "茶楼", "青楼", "塔楼", "钟楼",
            "鼓楼", "城楼", "阁楼", "上楼", "下楼", "进楼", "出楼", "幽谷", "深谷", "低谷", "峡谷", "河谷",
            "领域", "区域", "地域", "海域", "空域", "疆域", "异域", "外域", "圣域", "神域", "魔域", "鬼域",
            "星域", "星球", "星系", "大陆", "位面", "秘境", "遗迹", "小山村", "小城镇", "大城市", "老百姓",
            "不知道", "不可能", "没什么", "没关系", "忍不住", "不由得", "为什么", "怎么样", "事实上", "实际上",
            "小阁楼", "大院子", "城门口", "山脚下", "大殿内", "大殿中", "客厅", "卧室", "厨房", "书房",
            "厢房", "偏房", "正房", "客房", "病房", "牢房", "茅屋", "木屋", "石屋", "小楼", "阁老", "内阁",
            "总管", "分舵", "总部", "分部", "分院", "总院", "山脉", "山岭", "海港", "海湾", "海岛", "岛屿",
            "大河", "小河", "大江", "江河", "湖泊", "小溪", "溪流", "荒漠", "沙漠", "草原", "戈壁", "平原",
            "盆地", "高原", "城镇", "乡村", "村落", "村子", "屯子", "集市", "坊市", "夜市", "鬼市", "黑市",
            "茶馆", "酒馆", "客栈", "旅馆", "宾馆", "酒店", "饭店", "商店", "店铺", "药铺", "书店", "大厦",
            "小区", "住宅", "别墅", "庄园", "农庄", "山庄", "宅院", "府衙", "县衙", "皇宫", "王宫", "宫廷",
            "深宫", "冷宫", "后宫", "东宫", "寝宫", "神庙", "寺庙", "古刹", "道观", "观音", "高塔", "宝塔",
            "石塔", "山洞", "石洞", "溶洞", "树洞", "地洞", "地牢", "天牢", "大牢", "监狱", "看守所",
            "拘留所", "大军", "敌军", "友军", "叛军", "援军", "孤军", "全军", "三军", "禁军", "边军", "海军",
            "陆军", "空军", "将军", "大将", "主将", "副将", "偏将", "女将", "老将", "猛将", "神将", "天将",
            "魔将", "鬼将", "战将", "名将", "小将", "将领", "军团", "兵团", "师团", "战队", "小队", "大队",
            "中队", "分队", "卫队", "团队", "舰队", "船队", "车队", "商队", "马队", "队伍", "联军", "同盟",
            "联盟", "仙盟", "魔盟", "商盟", "武盟", "妖盟", "黑帮", "大帮", "小帮", "丐帮", "邪教", "魔教",
            "圣教", "正教", "宗教", "国教", "道教", "佛教", "神教", "血教", "祖师", "老祖", "宗师", "正宗",
            "祖宗", "大宗", "小宗", "本宗", "贵宗", "名宗", "仙宗", "魔宗", "剑宗", "刀宗", "枪宗", "丹宗",
            "器宗", "阵宗", "符宗", "鬼宗", "尸宗", "血宗", "妖宗", "流派", "门派", "大派", "小派", "正派",
            "邪派", "名派", "反派", "党派", "学派", "本派", "贵派", "两派", "各派", "诸派", "一派", "气派",
            "做派", "作风", "天界", "仙界", "魔界", "妖界", "鬼界", "冥界", "神界", "灵界", "凡界", "下界",
            "上界", "外界", "内界", "各界", "万界", "三界", "六界", "境界", "眼界", "地界", "交界", "结界",
            "阵界", "星界", "异界", "虚界", "幻界", "梦界", "新闻", "报道", "公告", "发布会", "记者会",
            "运动会", "研讨会", "演唱会", "董事会", "股东会", "学生会", "居委会", "村委会", "组委会",
            "红十字会", "老地方", "新地方", "好地方", "什么地方", "居民楼", "教学楼", "办公楼", "宿舍楼",
            "写字楼", "综合楼", "实验楼", "公寓楼", "家属楼", "筒子楼", "丘陵地区", "山区", "地区", "郊区",
            "市区", "新区", "老区", "景区", "园区", "战区", "军区", "矿区", "灾区", "禁区", "盲区", "误区",
            "片区", "学区", "社区", "饲养区", "风景区", "工业区", "商业区", "住宅区", "生活区", "核心区",
            "缓冲区", "地方医院", "人民医院", "中心医院", "第一医院", "附属医院", "综合医院", "精神医院",
            "种子世界", "精神世界", "现实世界", "虚拟世界", "内心世界", "魔法世界", "修仙世界", "中等学府",
            "高等学府", "顶级学府", "知名学府", "饲养基地", "秘密基地", "军事基地", "训练基地", "生产基地",
            "研发基地", "航天基地", "空军基地", "海军基地", "后勤基地", "国公府", "侯爷府", "将军府",
            "宰相府", "丞相府", "尚书府", "侍郎府", "太傅府", "王爷府", "亲王府", "世子府", "公主府",
            "郡主府", "城主府", "宗主府", "族长府", "知府", "县府", "首府", "学府", "幕府", "洞天福地",
            "日军", "美军", "国军", "国民党军", "八路军", "新四军", "解放军", "红军", "皇军", "伪军",
            "知县", "县令", "工作室", "中介公司", "没落贵族", "帝国贵族", "黑人护卫", "咖啡馆", "图书馆",
            "体育馆", "博物馆", "美术馆", "大使馆", "领事馆", "纪念馆", "展览馆", "殡仪馆", "游泳馆",
            "健身馆", "游击区", "巍峨青山", "副掌院", "文明世界", "星辰大海", "圣子派"
        )
        private val GENERIC_LOC_ORG_PREFIX_FRAGMENTS = setOf(
            "老式", "新式", "大型", "小型", "中型", "巨型", "微型", "普通", "高级", "低级", "初级", "中级",
            "顶级", "中等", "高等", "初等", "地方", "本地", "外地", "公共", "私人", "民用", "军用", "官方",
            "民间", "秘密", "公开", "独立", "联合", "饲养", "种植", "生产", "加工", "制造", "实验", "研究",
            "训练", "教学", "办公", "居民", "住宅", "商业", "工业", "农业", "军事", "科技", "文化", "教育",
            "卫生", "医疗", "交通", "金融", "旅游", "娱乐", "体育", "丘陵", "平原", "山地", "森林", "沙漠",
            "海洋", "宇宙", "虚空", "混沌", "精神", "现实", "虚拟", "未知", "神秘", "古老", "破旧", "荒废",
            "繁华", "热闹", "偏僻", "遥远", "附近", "周边", "周围"
        )

        private const val SUBJ_VERBS =
            "说道|笑道|冷笑道|沉声道|轻声道|低声道|问道|叹道|喝道|喊道|怒道|叫道|答道|回道|" +
                "喃喃道|解释道|提醒道|吩咐道|回应道|反问道|追问道|惊呼道|苦笑道|淡淡道|微笑道|" +
                "朗声道|开口道|缓缓道|继续道|补充道|打断道|" +
                "道：|说：|问：|笑：|喊：|叫：|叹：|道“|说“|问“|笑“|喝“|叹“|说，\"|说，“|" +
                "道，|笑了一声|叹了口气|摇了摇头|点了点头|皱了皱眉|皱眉|眉头一皱|眉头微皱|" +
                "挑了挑眉|微微一愣|微微一笑|微微点头|淡淡一笑|脸色一变|脸色微变|神色一变|面色一变|" +
                "目光微沉|目光一凝|嘴角微扬|心中一动|心中暗道|心里暗道|深吸一口气|摆了摆手|" +
                "笑了笑|愣了一下|沉默了|沉默片刻|闻言|见状|冷哼一声|抱拳|拱手|站起身|转过身|" +
                "抬起头|低下头|睁开眼|眯起眼|看向|望向|望着|盯着|看着|瞥了|扫了|瞪了|接过|收起|" +
                "握紧|掏出|取出|拔出|祭出|拍了拍|拉住|走上前|走了过来|走了过去|" +
                "的目光|的眼神|的眉头|的嘴角|的脸上|的脸色|的神色|的声音|的身影|的手中|的心中|的心里|的脑海"
        private const val OBJ_PREPS =
            "看着|望着|盯着|瞥了|瞪了|拉住|扶起|拍了拍|打量着|询问|告诉|提醒|递给|交给|" +
                "冲着|朝着|对着|看向|望向|对|向|朝|冲|问|唤|叫|喊|帮|替|陪|跟|被|让|将|把"
        private const val PUNCT_BREAK = """(?:$|[，。！？、；：“”‘’（）【】《》「」『』\s,.\-!?:])"""

        private val SUBJ_PATTERN = Regex("""([\u4e00-\u9fff]{2,5})(?=(?:$SUBJ_VERBS))""")
        private val OBJ_PATTERN = Regex("""(?:$OBJ_PREPS)([\u4e00-\u9fff]{2,4})(?=$PUNCT_BREAK|[的说问道笑也都在又就还便才])""")
        private val VOC_PATTERN = Regex("""[“「『]([\u4e00-\u9fff]{2,4})[，！、]""")

        private val HONORIFIC_ALTS = HONORIFIC_SUFFIXES.joinToString("|") { Regex.escape(it) }
        private val HONORIFIC_PATTERN = Regex("""([\u4e00-\u9fff]{1,5})($HONORIFIC_ALTS)""")

        private val SHORT_TITLE_ALTS = SHORT_TITLE_SURNAME_SUFFIXES.joinToString("|") { Regex.escape(it) }
        private val SHORT_TITLE_PATTERN = Regex(
            """(?<![\u4e00-\u9fff])([\u4e00-\u9fff](?:$SHORT_TITLE_ALTS))(?=$PUNCT_BREAK|[的说问道笑也都在又就还便才])"""
        )
        private val FRAME_PATTERNS = listOf(
            SUBJ_PATTERN to 2,
            OBJ_PATTERN to 1,
            VOC_PATTERN to 1,
            SHORT_TITLE_PATTERN to 1
        )

        private val ALNUM_NAME_PATTERN = Regex(
            """(?<![A-Za-z0-9_./:-])([A-Z][A-Za-z0-9_-]{1,15})(?![A-Za-z0-9_./:-])"""
        )

        private const val LOC_LONG_SUFFIXES =
            "星系|星域|星球|大陆|位面|秘境|遗迹|广场|大厦|小区|酒店|别墅|山庄|庄园|" +
                "山脉|森林|湖泊|沙漠|草原|盆地|高原|海峡|半岛|港口|渡口|遗址|分舵"
        private const val LOC_SINGLE_SUFFIXES = "城镇村郡州省域界洲国岛港湾山峰岭谷崖渊海湖江河关乡县市区街巷殿阁楼府馆亭塔"
        private val LOC_PATTERN = Regex(
            """([\u4e00-\u9fff]{1,8}(?:$LOC_LONG_SUFFIXES)|[\u4e00-\u9fff]{2,8}[$LOC_SINGLE_SUFFIXES])"""
        )

        private const val ORG_LONG_SUFFIXES =
            "宗门|道宗|剑宗|魔宗|仙宗|圣宗|神宗|学院|研究院|科学院|研究所|实验室|" +
                "事务所|俱乐部|委员会|派出所|公安局|出版社|电视台|航空公司|" +
                "协会|公会|商会|教会|帮会|盟会|集团|银行|舰队|基地|战队|军团|兵团|" +
                "佣兵团|骑士团|冒险团|海贼团|猎人团|帝国|王国|王朝|朝廷|世家|皇朝|医院|镖局"
        private const val ORG_SINGLE_SUFFIXES = "宗派盟帮局司卫院堂社署族"
        private val ORG_PATTERN = Regex(
            """([\u4e00-\u9fff]{1,8}(?:$ORG_LONG_SUFFIXES)|[\u4e00-\u9fff]{2,8}[$ORG_SINGLE_SUFFIXES])"""
        )
        private val ORG_CTX_SUFFIX_PATTERN = Regex(
            """(?:加入|拜入|出自|创立|掌管|投靠|身为|乃是|灭了)([\u4e00-\u9fff]{2,5}[门教帮会派宗团])(?=$PUNCT_BREAK|[的弟子长老门主掌门教主帮主会长团长人中下内])"""
        )
        private val LOC_PREFIX_TRIGGERS = Regex("""(?:来到|前往|抵达|位于|回到|进入|走出|离开|逃往|赶往|坐落于?)""")
        private val ORG_PREFIX_TRIGGERS = Regex("""(?:加入|拜入|出自|创立|掌管|投靠|身为|所属)""")

        private val LOC_ORG_BREAK_CHARS = setOf(
            '的', '了', '着', '过', '是', '在', '有', '和', '与', '及', '或', '到', '去', '来', '回', '进', '出',
            '入', '离', '往', '朝', '向', '把', '被', '让', '将', '给', '从', '对', '为', '于', '这', '那', '某',
            '其', '全', '满', '整', '半', '各', '每', '零', '〇', '一', '二', '三', '四', '五', '六', '七', '八',
            '九', '十', '百', '千', '万', '亿', '几', '多', '数', '字', '级', '座', '片', '块', '条', '根', '张',
            '栋', '幢', '间', '所', '家', '个', '只', '色', '种', '类', '别', '打', '搬', '绕', '开', '关', '拆',
            '买', '租', '占', '逃', '跑', '飞', '走', '吃', '喝', '坐', '站', '躺', '看', '听', '望', '盯', '说',
            '讲', '问', '答', '笑', '哭', '叫', '喊', '见', '登', '爬', '踏'
        )
        private val LOC_ORG_HARD_CHARS = setOf(
            '的', '了', '着', '过', '是', '在', '有', '和', '与', '及', '或', '也', '都', '就', '还', '又', '很',
            '更', '最', '这', '那', '哪', '个', '些', '么', '吗', '呢', '啊', '吧', '把', '被', '从', '对', '为',
            '以', '而', '但', '却', '所', '其', '谁', '不', '我', '你', '他', '她', '它', '两', '几', '半', '每',
            '各', '怎', '到', '打', '搬', '绕', '吃', '喝', '做'
        )
        private val URL_OR_CODE_RE = Regex("""(?i)(?:https?://|www\.|function\(|</?\w+|;\s*$|\bvar\b|\bconst\b)""")
    }
}
