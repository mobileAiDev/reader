package com.ldp.reader.sourceengine.content.v8

import com.ldp.reader.sourceengine.content.ContentGarbleInspector
import com.ldp.reader.sourceengine.content.STRICT_HTML_TAG_REGEX
import kotlin.math.max

data class V8ChapterInput(
    val index: Int,
    val title: String,
    val content: String,
    val contentQualitySignal: V8ContentQualitySignal? = null
)

data class V8ContentQualitySignal(
    val qualityScore: Int,
    val coherenceScore: Int,
    val cleanedLength: Int,
    val warnings: List<String> = emptyList()
)

enum class V8ChapterQualityType {
    CLEAN_STORY,
    CLEAN_WITH_TRIM,
    NON_STORY,
    BAD_EXTRACTION,
    TOO_SHORT_UNCERTAIN,
    MIXED_EXTRACTION_UNCERTAIN
}

data class V8QualityMetrics(
    val originalChars: Int,
    val cleanedChars: Int,
    val removedChars: Int,
    val totalLines: Int,
    val removedLines: Int,
    val shellLines: Int,
    val codeLines: Int,
    val navLines: Int,
    val siteLines: Int,
    val metaLines: Int,
    val chineseCharRatio: Double,
    val narrativeSentenceCount: Int,
    val shellLineRatio: Double,
    val removedCharRatio: Double
)

data class V8ChapterQualityResult(
    val chapterIndex: Int,
    val chapterTitle: String,
    val type: V8ChapterQualityType,
    val cleanText: String,
    val confidence: Double,
    val reasons: List<String>,
    val metrics: V8QualityMetrics
) {
    val usableForStory: Boolean
        get() = type == V8ChapterQualityType.CLEAN_STORY || type == V8ChapterQualityType.CLEAN_WITH_TRIM
}

class V8ChapterQualityGate {
    fun inspect(chapter: V8ChapterInput): V8ChapterQualityResult {
        val normalizedTitle = cleanTitle(chapter.title)
        val normalizedText = normalizeRaw(chapter.content)
        val lines = normalizedText
            .split('\n')
            .map { line -> line.trim() }
            .filter { line -> line.isNotEmpty() }

        val keptLines = ArrayList<String>()
        val reasons = ArrayList<String>()
        var removedLines = 0
        var shellLines = 0
        var codeLines = 0
        var navLines = 0
        var siteLines = 0
        var metaLines = 0

        lines.forEachIndexed { index, rawLine ->
            val lineSignals = classifyLine(rawLine)
            if (lineSignals.shell) shellLines += 1
            if (lineSignals.code) codeLines += 1
            if (lineSignals.nav) navLines += 1
            if (lineSignals.site) siteLines += 1
            if (lineSignals.meta) metaLines += 1

            val edgeLine = isEdgeLine(index, lines.size)
            val narrative = isNarrativeLine(rawLine)
            val isPaginationMarkerLine = paginationMarkerLinePattern.matches(rawLine) && !narrative
            val removeWholeLine = lineSignals.code ||
                lineSignals.recommendation ||
                isPaginationMarkerLine ||
                lineSignals.nav && (edgeLine || !narrative) ||
                lineSignals.site && (edgeLine || !narrative) ||
                lineSignals.ad && !narrative

            if (removeWholeLine) {
                removedLines += 1
                return@forEachIndexed
            }

            val stripped = stripInlineShell(rawLine).trim()
            if (stripped.isBlank()) {
                removedLines += 1
            } else {
                keptLines.add(stripped)
            }
        }

        val cleanText = normalizeParagraphs(keptLines.joinToString("\n"))
        val metrics = buildMetrics(
            originalText = normalizedText,
            cleanText = cleanText,
            totalLines = lines.size,
            removedLines = removedLines,
            shellLines = shellLines,
            codeLines = codeLines,
            navLines = navLines,
            siteLines = siteLines,
            metaLines = metaLines
        )

        val rawFirstLine = lines.firstOrNull().orEmpty()
        val type = resolveQualityType(
            signal = chapter.contentQualitySignal,
            title = normalizedTitle,
            cleanText = cleanText,
            rawFirstLine = rawFirstLine,
            metrics = metrics,
            reasons = reasons
        )
        if (metrics.removedChars > 0 && type == V8ChapterQualityType.CLEAN_WITH_TRIM) {
            reasons.add("trimmed shell chars=${metrics.removedChars} lines=${metrics.removedLines}")
        }
        if (metrics.codeLines > 0) reasons.add("code/page chrome lines=${metrics.codeLines}")
        if (metrics.siteLines > 0) reasons.add("site shell lines=${metrics.siteLines}")
        if (metrics.navLines > 0) reasons.add("navigation shell lines=${metrics.navLines}")
        if (metrics.metaLines > 0 && type == V8ChapterQualityType.NON_STORY) {
            reasons.add("non-story meta signals=${metrics.metaLines}")
        }

        return V8ChapterQualityResult(
            chapterIndex = chapter.index,
            chapterTitle = normalizedTitle,
            type = type,
            cleanText = cleanText,
            confidence = confidenceFor(type, metrics),
            reasons = reasons.distinct().take(8),
            metrics = metrics
        )
    }

    fun isAuthorNoteOrMetaChapter(title: String, body: String): Boolean {
        return Companion.isAuthorNoteOrMetaChapter(title, body)
    }

    private fun classifyChapter(
        title: String,
        cleanText: String,
        rawFirstLine: String,
        metrics: V8QualityMetrics,
        reasons: MutableList<String>
    ): V8ChapterQualityType {
        val puaInspection = ContentGarbleInspector.inspectPua(cleanText)
        if (puaInspection.isSevere) {
            reasons.add("custom font PUA garbled text detected (count=${puaInspection.puaCount})")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        if (ContentGarbleInspector.hasMojibakeOrReplacementGarble(cleanText)) {
            reasons.add("charset replacement or mojibake garbled text detected")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        val numberedTitle = isNumberedChapterTitle(title)
        val explicitNumberedBonus = numberedTitle &&
            explicitNumberedBonusPatterns.any { pattern -> pattern.containsMatchIn(title) }
        val strongTitleMeta = strongNonStoryTitlePatterns.any { pattern -> pattern.containsMatchIn(title) }
        val weakTitleMeta = weakNonStoryTitlePatterns.any { pattern -> pattern.containsMatchIn(title) }
        val bodyMetaHits = countNonStoryBodyMetaHits(cleanText)
        val placeholderOnly = looksLikeSitePlaceholderOnly(cleanText)
        val placeholderTeaser = looksLikeSitePlaceholderTeaser(cleanText)
        val hasStoryShape = metrics.cleanedChars >= 180 &&
            metrics.narrativeSentenceCount >= 2 &&
            metrics.chineseCharRatio >= 0.55

        val quickSoup by lazy(LazyThreadSafetyMode.NONE) {
            V8FragmentCoherenceAnalyzer.quickSoupRisk(title, cleanText)
        }
        val proseSoupOverride by lazy(LazyThreadSafetyMode.NONE) {
            isProseSoupOverride(cleanText, quickSoup)
        }
        if (explicitNumberedBonus && !placeholderOnly && !proseSoupOverride) {
            reasons.add("numbered chapter carries explicit non-story marker")
            return V8ChapterQualityType.NON_STORY
        }
        val firstBodyLine = cleanText.lineSequence().firstOrNull()?.trim().orEmpty()
        val bodyOpeningExplicitBonus = listOf(rawFirstLine, firstBodyLine).any { line ->
            line.length in 4..40 &&
                isNumberedChapterTitle(line) &&
                explicitNumberedBonusPatterns.any { pattern -> pattern.containsMatchIn(line) }
        }
        if (bodyOpeningExplicitBonus && !placeholderOnly && !proseSoupOverride) {
            reasons.add("body opening heading carries explicit non-story marker")
            return V8ChapterQualityType.NON_STORY
        }
        if (!numberedTitle && strongTitleMeta && !placeholderOnly && !proseSoupOverride) {
            reasons.add("title indicates non-story chapter")
            return V8ChapterQualityType.NON_STORY
        }
        if (!numberedTitle &&
            weakTitleMeta &&
            (!hasStoryShape || metrics.cleanedChars <= 1_200 || (metrics.cleanedChars <= 1_500 && bodyMetaHits >= 2)) &&
            !placeholderOnly &&
            !proseSoupOverride
        ) {
            reasons.add("weak title meta indicates non-story chapter")
            return V8ChapterQualityType.NON_STORY
        }
        if (!numberedTitle && !placeholderOnly && !proseSoupOverride && nonStoryBodyStartPattern.containsMatchIn(cleanText.trimStart())) {
            reasons.add("body opening indicates author note or meta chapter")
            return V8ChapterQualityType.NON_STORY
        }
        if (bodyMetaHits >= 4 && metrics.narrativeSentenceCount <= 3) {
            reasons.add("body meta dominates narrative")
            return V8ChapterQualityType.NON_STORY
        }

        val severeCode = metrics.totalLines > 0 && metrics.codeLines >= max(3, metrics.totalLines / 4)
        val severeShell = metrics.shellLineRatio >= 0.55 || metrics.removedCharRatio >= 0.65
        if ((severeCode || severeShell) && !hasStoryShape) {
            reasons.add("page shell dominates and clean story is insufficient")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        val trimmedClean = cleanText.trimEnd()
        val truncatedTeaserPreview = metrics.cleanedChars in 1..249 &&
            bodyMetaHits == 0 &&
            (title.contains("APP免费") || trimmedClean.endsWith("...") || trimmedClean.endsWith("…")) &&
            (!strongTitleMeta || (numberedTitle && title.contains("APP免费")))
        if (placeholderTeaser) {
            reasons.add("site placeholder or teaser placeholder dominates chapter")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        if (truncatedTeaserPreview) {
            reasons.add("truncated teaser preview lacks full chapter body")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        if (!hasStoryShape &&
            metrics.cleanedChars in 1..240 &&
            (strongTitleMeta || bodyMetaHits >= 1) &&
            !proseSoupOverride &&
            metrics.codeLines == 0 &&
            !placeholderOnly
        ) {
            reasons.add("short non-story notice lacks narrative shape")
            return V8ChapterQualityType.NON_STORY
        }
        if (metrics.cleanedChars in 1..240 && antiPiracyBegPattern.containsMatchIn(cleanText)) {
            reasons.add("anti-piracy notice replaces chapter body")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        if (hasDuplicateOpeningCorruption(cleanText)) {
            reasons.add("duplicate opening block indicates broken extraction")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        if (metrics.cleanedChars < 120) {
            reasons.add("clean text too short after shell removal")
            return if (metrics.shellLines > 0 || placeholderOnly) {
                V8ChapterQualityType.BAD_EXTRACTION
            } else {
                V8ChapterQualityType.TOO_SHORT_UNCERTAIN
            }
        }
        if (!hasStoryShape) {
            reasons.add("clean text lacks stable narrative shape")
            return V8ChapterQualityType.MIXED_EXTRACTION_UNCERTAIN
        }
        return if (metrics.removedChars > 0 || metrics.removedLines > 0) {
            V8ChapterQualityType.CLEAN_WITH_TRIM
        } else {
            V8ChapterQualityType.CLEAN_STORY
        }
    }

    private fun resolveQualityType(
        signal: V8ContentQualitySignal?,
        title: String,
        cleanText: String,
        rawFirstLine: String,
        metrics: V8QualityMetrics,
        reasons: MutableList<String>
    ): V8ChapterQualityType {
        val warnings = signal?.warnings?.toSet().orEmpty()
        if ("cleanup-ratio-unusable" in warnings ||
            "charset-mojibake-garbled" in warnings ||
            "shuffled-dom-antitheft" in warnings
        ) {
            reasons.add("content quality signal reports unusable extraction")
            return V8ChapterQualityType.BAD_EXTRACTION
        }
        val candidateReasons = ArrayList<String>()
        val classified = classifyChapter(title, cleanText, rawFirstLine, metrics, candidateReasons)
        if ("content-unusable" in warnings) {
            val isGenuineShortNonStory = classified == V8ChapterQualityType.NON_STORY &&
                cleanText.isNotBlank() &&
                !isShellOnlyExtraction(cleanText, metrics) &&
                !looksLikeSitePlaceholderOnly(cleanText)
            return if (isGenuineShortNonStory) {
                reasons.addAll(candidateReasons)
                classified
            } else {
                reasons.add("content quality signal reports unusable extraction")
                V8ChapterQualityType.BAD_EXTRACTION
            }
        }
        reasons.addAll(candidateReasons)
        return classified
    }

    private fun isProseSoupOverride(
        cleanText: String,
        quickSoup: V8FragmentSoupResult
    ): Boolean {
        if (!quickSoup.confirmed) return false
        if (quickSoup.distinctForeignNames < 3 || quickSoup.singletonNameRatio < 0.75) return false
        return !isStructuredRevisionLog(cleanText)
    }

    private fun isStructuredRevisionLog(cleanText: String): Boolean {
        val nonEmptyLines = cleanText.lineSequence()
            .map { line -> line.trim() }
            .filter { line -> line.isNotEmpty() }
            .toList()
        if (nonEmptyLines.isEmpty()) return false
        val anyLineHasVerb = nonEmptyLines.any { line -> revisionVerbPattern.containsMatchIn(line) }
        val editLines = nonEmptyLines.count { line ->
            val hasVerb = revisionVerbPattern.containsMatchIn(line)
            val hasOrdinal = revisionChapterOrdinalPattern.containsMatchIn(line)
            val hasItemOrTime = revisionItemOrTimestampPattern.containsMatchIn(line)
            (hasOrdinal && hasVerb) ||
                (hasItemOrTime && hasVerb) ||
                (anyLineHasVerb && revisionLeadingOrdinalLinePattern.containsMatchIn(line))
        }
        return editLines >= 3 || editLines * 4 >= nonEmptyLines.size
    }

    private fun isShellOnlyExtraction(cleanText: String, metrics: V8QualityMetrics): Boolean {
        if (cleanText.isBlank()) return true
        if (metrics.codeLines > 0 && metrics.narrativeSentenceCount == 0) return true
        return metrics.totalLines > 0 && metrics.shellLineRatio >= 0.75 && metrics.narrativeSentenceCount == 0
    }

    private fun looksLikeSitePlaceholderOnly(cleanText: String): Boolean {
        if (cleanText.isBlank()) return false
        if (!sitePlaceholderPhrasePattern.containsMatchIn(cleanText)) return false
        if (countNonStoryBodyMetaHits(cleanText) >= 1) return false
        val stripped = cleanText
            .replace(sitePlaceholderPhrasePattern, " ")
            .replace(bookTitleWrapPattern, " ")
            .replace(placeholderHeadingLinePattern, " ")
            .replace(placeholderIgnorableCharsPattern, "")
        return stripped.length < 6
    }

    private fun looksLikeSitePlaceholderTeaser(cleanText: String): Boolean {
        if (cleanText.isBlank()) return false
        if (!sitePlaceholderPhrasePattern.containsMatchIn(cleanText)) return false
        if (countNonStoryBodyMetaHits(cleanText) >= 1) return false
        val stripped = cleanText
            .replace(sitePlaceholderPhrasePattern, " ")
            .replace(bookTitleWrapPattern, " ")
            .replace(placeholderHeadingLinePattern, " ")
            .replace(placeholderIgnorableCharsPattern, "")
        return stripped.length < 180
    }

    private fun hasDuplicateOpeningCorruption(cleanText: String): Boolean {
        val trimmed = cleanText.trim()
        if (trimmed.length < 600) return false
        val head = trimmed.take(80)
        if (head.count { char -> char in '\u4e00'..'\u9fff' } < 40) return false
        val firstDup = trimmed.indexOf(head, startIndex = 80)
        if (firstDup == -1) return false
        // Exclude synthetic repetitive prose (3+ identical copies) and require either an opening-prefix
        // echo (80..240 chars) or a whole-chapter double paste (~50% split).
        if (trimmed.indexOf(head, startIndex = firstDup + 80) != -1) return false
        val isOpeningEcho = firstDup in 80..240
        val isWholeChapterDouble = firstDup >= 500 &&
            firstDup * 2 in (trimmed.length - 120)..(trimmed.length + 120)
        return isOpeningEcho || isWholeChapterDouble
    }

    private fun buildMetrics(
        originalText: String,
        cleanText: String,
        totalLines: Int,
        removedLines: Int,
        shellLines: Int,
        codeLines: Int,
        navLines: Int,
        siteLines: Int,
        metaLines: Int
    ): V8QualityMetrics {
        val originalChars = originalText.length
        val cleanedChars = cleanText.length
        val removedChars = (originalChars - cleanedChars).coerceAtLeast(0)
        val chineseChars = cleanText.count { char -> char in '\u4e00'..'\u9fff' }
        val narrativeSentences = sentenceEndPattern.split(cleanText)
            .map { sentence -> sentence.trim() }
            .count { sentence -> sentence.length >= 8 && !isMostlyShell(sentence) }
        return V8QualityMetrics(
            originalChars = originalChars,
            cleanedChars = cleanedChars,
            removedChars = removedChars,
            totalLines = totalLines,
            removedLines = removedLines,
            shellLines = shellLines,
            codeLines = codeLines,
            navLines = navLines,
            siteLines = siteLines,
            metaLines = metaLines,
            chineseCharRatio = if (cleanedChars == 0) 0.0 else chineseChars.toDouble() / cleanedChars,
            narrativeSentenceCount = narrativeSentences,
            shellLineRatio = if (totalLines == 0) 0.0 else shellLines.toDouble() / totalLines,
            removedCharRatio = if (originalChars == 0) 0.0 else removedChars.toDouble() / originalChars
        )
    }

    private fun classifyLine(line: String): LineSignals {
        val code = codePatterns.any { pattern -> pattern.containsMatchIn(line) }
        val url = urlPatterns.any { pattern -> pattern.containsMatchIn(line) }
        val nav = navPatterns.any { pattern -> pattern.containsMatchIn(line) }
        val site = sitePatterns.any { pattern -> pattern.containsMatchIn(line) }
        val ad = adPatterns.any { pattern -> pattern.containsMatchIn(line) }
        val recommendation = recommendationPatterns.any { pattern -> pattern.containsMatchIn(line) }
        val meta = strongNonStoryTitlePatterns.any { pattern -> pattern.containsMatchIn(line) } ||
            weakNonStoryTitlePatterns.any { pattern -> pattern.containsMatchIn(line) } ||
            nonStoryBodyPatterns.any { pattern -> pattern.containsMatchIn(line) }
        return LineSignals(
            shell = code || url || nav || site || ad || recommendation,
            code = code,
            nav = nav,
            site = site || url,
            ad = ad,
            recommendation = recommendation,
            meta = meta
        )
    }

    private fun stripInlineShell(line: String): String {
        var value = line
        inlineShellPatterns.forEach { pattern -> value = value.replace(pattern, "") }
        return value
    }

    private fun isNarrativeLine(line: String): Boolean {
        val chineseChars = line.count { char -> char in '\u4e00'..'\u9fff' }
        val punctuation = line.count { char -> char == '。' || char == '！' || char == '？' || char == '”' || char == '；' }
        return chineseChars >= 16 && punctuation >= 1 && !isMostlyShell(line)
    }

    private fun isMostlyShell(line: String): Boolean {
        val signals = classifyLineWithoutMeta(line)
        if (!signals.shell) return false
        val chineseChars = line.count { char -> char in '\u4e00'..'\u9fff' }
        val shellWeight = listOf(signals.code, signals.nav, signals.site, signals.ad, signals.recommendation)
            .count { value -> value }
        return shellWeight >= 2 || chineseChars < 18
    }

    private fun classifyLineWithoutMeta(line: String): LineSignals {
        val code = codePatterns.any { pattern -> pattern.containsMatchIn(line) }
        val url = urlPatterns.any { pattern -> pattern.containsMatchIn(line) }
        val nav = navPatterns.any { pattern -> pattern.containsMatchIn(line) }
        val site = sitePatterns.any { pattern -> pattern.containsMatchIn(line) }
        val ad = adPatterns.any { pattern -> pattern.containsMatchIn(line) }
        val recommendation = recommendationPatterns.any { pattern -> pattern.containsMatchIn(line) }
        return LineSignals(
            shell = code || url || nav || site || ad || recommendation,
            code = code,
            nav = nav,
            site = site || url,
            ad = ad,
            recommendation = recommendation,
            meta = false
        )
    }

    private fun isEdgeLine(index: Int, size: Int): Boolean {
        if (size <= 4) return true
        return index < 6 || index >= size - 8 || index < size / 8 || index >= size * 7 / 8
    }

    private fun isNumberedChapterTitle(title: String): Boolean {
        return Companion.isNumberedChapterTitle(title)
    }

    private fun confidenceFor(type: V8ChapterQualityType, metrics: V8QualityMetrics): Double {
        return when (type) {
            V8ChapterQualityType.CLEAN_STORY -> 0.95
            V8ChapterQualityType.CLEAN_WITH_TRIM -> (0.82 + metrics.removedCharRatio.coerceAtMost(0.12)).coerceAtMost(0.92)
            V8ChapterQualityType.NON_STORY -> 0.88
            V8ChapterQualityType.BAD_EXTRACTION -> (0.80 + metrics.shellLineRatio.coerceAtMost(0.18)).coerceAtMost(0.98)
            V8ChapterQualityType.TOO_SHORT_UNCERTAIN -> 0.58
            V8ChapterQualityType.MIXED_EXTRACTION_UNCERTAIN -> 0.62
        }
    }

    private fun normalizeRaw(value: String): String {
        return value
            .replace(htmlScriptPattern, "\n")
            .replace(htmlStylePattern, "\n")
            .replace(STRICT_HTML_TAG_REGEX, "\n")
            .replace(malformedDivAttrPattern, "\n")
            .replace(trailingTruncatedHtmlTagPattern, "")
            .replace(htmlSpaceEntityPattern, " ")
            .replace(htmlAmpEntityPattern, "&")
            .replace(htmlLtEntityPattern, "<")
            .replace(htmlGtEntityPattern, ">")
            .replace('\u3000', ' ')
            .replace(horizontalWhitespacePattern, " ")
            .replace(multiNewlinePattern, "\n\n")
            .trim()
    }

    private fun normalizeParagraphs(value: String): String {
        return value
            .replace(horizontalWhitespacePattern, " ")
            .replace(lineSurroundingSpacesPattern, "\n")
            .replace(multiNewlinePattern, "\n\n")
            .trim()
    }

    private fun cleanTitle(value: String): String {
        return normalizeTitle(value)
    }

    private data class LineSignals(
        val shell: Boolean,
        val code: Boolean,
        val nav: Boolean,
        val site: Boolean,
        val ad: Boolean,
        val recommendation: Boolean,
        val meta: Boolean
    )

    companion object {
        private val sentenceEndPattern = Regex("""[。！？；\n]+""")

        private val urlPatterns = listOf(
            Regex("""(?i)https?://\S+"""),
            Regex("""(?i)\bwww\.[\w.-]+\.\w+\S*"""),
            Regex("""(?i)\b[\w.-]+\.(?:com|net|org|cn|cc|top|vip|info|xyz|me|io|co|la|tv|site|fun|ink|one|book|wang|icu|cx|tw|club|space|online|live|pro)\S*"""),
            Regex("""(?i)[ａ-ｚ０-９]{3,}[．.·](?:ｃｏｍ|ｎｅｔ|ｏｒｇ|ｃｎ|ｃｃ|ｉｃｕ|ｃｘ|ｔｗ|ｔｏｐ|ｘｙｚ|ｌａ)"""),
            Regex("""(?i)\bw\s*[·./]\s*w\s*[·./]\s*w\s*[·./][\w·./-]+(?:点|\.)(?:com|net|org|cn|cc|icu|cx|tw|la|top|xyz)""")
        )

        private val codePatterns = listOf(
            Regex("""(?i)\b(?:script|document|window|function|var |let |const |return |ajax|xhr|XMLHttpRequest|JSON\.stringify|localStorage|sessionStorage|setTimeout|decodeURIComponent)\b"""),
            STRICT_HTML_TAG_REGEX,
            Regex("""(?i)(?:class=|id=|href=|onclick=|src=|rel=|stylesheet)"""),
            Regex("""(?i)(?:\.appendChild|\.getElementById|\.querySelector|xhr\.send|fetch\(|eval\()"""),
            Regex("""^\s*[a-zA-Z_$][\w$]*\([^)]{0,80}\);\s*$""")
        )

        private val sitePatterns = listOf(
            Regex("""(?:笔趣阁|新笔趣阁|顶点小说|书趣阁|书海阁|书荒阁|书香阁|书迷楼|书包网|八一中文|八零电子书|六月中文|三七中文|四五中文|零点看书|爱下书|爱读书|棉花糖小说|飞卢小说|纵横中文网|起点中文网|创世中文网|云起书院|潇湘书院|红袖添香|晋江文学城|17K小说网|逐浪小说|塔读文学|番茄小说|七猫中文|掌阅|QQ阅读|纵横小说|刺猬猫|SF轻小说|磨铁中文网|黑岩阅读|网易云阅读)"""),
            Regex("""(?:小说网|中文网|文学网|阅读网|小说阅读网|书院|书城|书屋|书阁|看书网|电子书|轻小说|小说吧|书库|书楼)"""),
            Regex("""(?:全文免费阅读|免费阅读全文|最新章节|章节目录|无弹窗阅读|无广告阅读|手机阅读|wap版|手机版)""")
        )

        private val navPatterns = listOf(
            Regex("""^(?:登录|首页|目录|书详情|夜间|设置|手机|推荐|举报指南)$"""),
            Regex("""(?:上一章|下一章|返回目录|回到目录|章节目录|加入书架|加入收藏|投推荐票|推荐本书|阅读记录|书签|章节报错|开始阅读|继续阅读)"""),
            Regex("""(?:上一页|下一页|第\d+页|本章未完|点击下一页继续阅读|请翻页|返回书页|目录页)""")
        )

        private val adPatterns = listOf(
            Regex("""(?:订阅本章|请收藏本站|请记住本站|收藏本站|最新网址|最新地址|永久地址|备用网址|无弹窗|无广告|更新最快|首发最新|求收藏|求推荐票|求月票|app下载|下载APP|关注公众号|微信公众号|QQ群|书友群|打赏|投票|催更|防丢失|防迷路)"""),
            Regex("""(?:喜欢.+请大家收藏|方便下次阅读|本站域名|本站网址|本书来自|转载自|版权归作者所有|仅供交流学习)""")
        )

        private val recommendationPatterns = listOf(
            Regex("""(?:相关推荐|热门推荐|猜你喜欢|同类推荐|本周推荐|大家都在看|编辑推荐|精品推荐|新书推荐|完本推荐|排行榜|最近阅读|书友还看过)"""),
            Regex("""(?:傅总娇妻|总裁|豪门|娇妻|王妃|赘婿).*(?:推荐|阅读|最新章节)""")
        )

        private val inlineShellPatterns = listOf(
            Regex("""(?i)https?://\S+"""),
            Regex("""(?i)\bwww\.[\w.-]+\.\w+\S*"""),
            Regex("""(?i)(?<![A-Za-z0-9_])[A-Za-z0-9][A-Za-z0-9-]{2,28}\.(?:icu|cx|tw|xyz|top|la|cc|vip|site|ink|fun)(?![A-Za-z0-9])"""),
            Regex("""(?i)[ａ-ｚ０-９]{3,}[．.·](?:ｃｏｍ|ｎｅｔ|ｏｒｇ|ｃｎ|ｃｃ|ｉｃｕ|ｃｘ|ｔｗ|ｔｏｐ|ｘｙｚ|ｌａ)"""),
            Regex("""(?i)\bw\s*[·./]\s*w\s*[·./]\s*w\s*[·./][A-Za-z0-9·./_-]{2,28}(?:点|\.)(?:com|net|org|cn|cc|icu|cx|tw|la|top|xyz)"""),
            Regex("""[（(]\s*(?:第\s*)?\d{1,2}\s*/\s*\d{1,2}\s*(?:页)?\s*[)）]"""),
            Regex("""最近\s*转码\s*严重[，,\s]*让\s*我们\s*更有\s*动力[，,\s]*更新\s*更快[，,\s]*麻烦\s*你\s*动\s*动\s*小\s*手\s*退出\s*(?:阅读|畅读)?\s*模式[。！!\s]*(?:谢谢[！!。\s]*)?"""),
            Regex("""本书由[^\n。！？]{0,16}公众号整理制作[。！!]?\s*(?:关注\s*(?:vx|VX|微信)\s*(?:【[^】\n]{0,20}】)?\s*看书领现金红包[！!。]?)?"""),
            Regex("""(?i)(?:公告\s*[:：]\s*[^\n。！？]{0,50}?(?:APP|广告)[^\n。！？]{0,30}?[。！!]?\s*)?(?:支持\s*)?(?:安卓[，,]?\s*苹果[。.]?\s*)?请关注微信公众号[^\n。！？]{0,25}?appxsyd\s*[（(]?\s*按住三秒复制\s*[)）]?[^\n]*"""),
            Regex("""(?:请收藏本站|请记住本站|收藏本站|最新网址[:：]?\S*|最新地址[:：]?\S*|无弹窗阅读|无广告阅读|手机阅读|app下载|下载APP|关注公众号|微信公众号|书友群[:：]?\S*|QQ群[:：]?\S*)"""),
            Regex("""(?:本章未完，?请翻页|点击下一页继续阅读|上一章|下一章|返回目录|加入书架)""")
        )
        private val paginationMarkerLinePattern = Regex("""^.{0,45}[（(]\s*第\s*\d+\s*/\s*\d+\s*页\s*[)）]\s*$""")

        private val htmlScriptPattern = Regex("""(?is)<script\b.*?</script>""")
        private val htmlStylePattern = Regex("""(?is)<style\b.*?</style>""")
        private val malformedDivAttrPattern = Regex("""(?i)<div[a-z]+=&ot;[^\n]*""")
        private val trailingTruncatedHtmlTagPattern = Regex("""(?im)</?(?:p|div|br|span)\b[^>\n]*$""")
        private val htmlSpaceEntityPattern = Regex("""(?i)&nbsp;|&ensp;|&emsp;|&#160;""")
        private val htmlAmpEntityPattern = Regex("""(?i)&amp;""")
        private val htmlLtEntityPattern = Regex("""(?i)&lt;""")
        private val htmlGtEntityPattern = Regex("""(?i)&gt;""")
        private val horizontalWhitespacePattern = Regex("""[ \t\r]+""")
        private val lineSurroundingSpacesPattern = Regex(""" *\n *""")
        private val multiNewlinePattern = Regex("""\n{3,}""")
        private val whitespacePattern = Regex("""\s+""")

        private val numberedChapterTitlePatterns = listOf(
            Regex("""第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话节]"""),
            Regex("""^[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节](?:$|[：:、，,.\-\s].*)"""),
            Regex("""^\s*[0-9０-９]{1,5}\s*(?:\.(?![0-9０-９])|、)"""),
            Regex("""^\s*[0-9０-９]{1,5}\s+(?![年月日])\S+"""),
            Regex("""^\s*[0-9０-９]{1,5}\s*[:：]\s*\S+"""),
            Regex("""^\s*(?![0０]+\s*$)[0-9０-９]{1,5}\s*$"""),
            Regex("""^(?:chapter|chap\.?|ch\.?)\s*[0-9０-９]+""", RegexOption.IGNORE_CASE),
            Regex("""^【[^】]{1,80}】\s*[（(]\s*(?:第)?[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+(?:\s*[-~—–至到]\s*[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+)?\s*(?:[章节回篇话卷部节])?\s*[）)](?:$|[：:、，,.\-\s].*)""")
        )

        private val explicitNumberedBonusPatterns = listOf(
            Regex("""[【(（]\s*(?:番外|外传|外篇|请假|单章|感言|通知|公告|致谢|后记|作者的话|作者有话要说|修改进度|修改说明|修文进度|修文说明|修订进度|修订说明|作品相关)\s*[】)）]"""),
            Regex("""(?:第[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节]|^[0-9０-９零〇一二两三四五六七八九十百千万壹贰叁肆伍陆柒捌玖拾佰仟]+[章节回篇话卷部节]|^\s*[0-9０-９]{1,5}\s*(?:\.(?![0-9０-９])|[、:：]|\s)|^(?:chapter|chap\.?|ch\.?)\s*[0-9０-９]+)\s*(?:[：:\-—·]\s*)?(?:番外(?:[：:篇传一二两三四五六七八九十百0-9０-９（(【\s]|$)|请假(?:条|一天)?(?:[：:\s]|$)|单章(?:[：:\s]|$)|感言(?:[：:\s]|$)|求月票(?:[：:\s]|$)|上架感言|完本感言|完结感言|作者有话要说|作者的话)"""),
            Regex("""^\s*[0-9０-９]{1,5}\s*(?:\.(?![0-9０-９])|[、:：]|\s)\s*(?:外篇|外传|简介|作者说|通知|公告|致谢|后记|前言|序言|自序|代序|停更|更新说明|修改进度|修改说明|修文进度|修文说明|修订进度|修订说明|完结说明|人物设定|主角档案|人物档案|角色档案|作品相关)(?:$|[：:、，,.\-\s])"""),
            Regex("""(?:写不完|码不完|更不了|来不及|晚点|推迟|今天|今日|今晚|明天).{0,6}请假(?:一天|条)?(?:[：:\s]|$)|[，,、]\s*请假(?:一天|条)?$""")
        )

        private val strongNonStoryTitlePatterns = listOf(
            Regex("""(?:番外|外篇|外传|特别篇|彩蛋|小剧场|主角档案|人物档案|角色档案|人物介绍|角色介绍|人物设定|作品相关|行会相关|国器信息|世界观|境界划分|等级划分|势力划分|势力分布|装备介绍|功法介绍|背景介绍|内容简介|转贴|作者的话|作者说|作者有话要说|上架感言|完本感言|完结感言|请假|请假条|休息一天|停更|更新说明|更新调整|修改进度|修改说明|修文进度|修文说明|修订进度|修订说明|完结说明|通知|公告|卷末总结|新书|新书发布|新书预告|推书|推一本书|推荐一本书|番外说明|中奖|抽奖|求票|求月票|致谢|写在最后|后记|前言|序言|自序|代序|题外话|致读者|写作计划|完结|写给书友|书友的一封信|茶话会)"""),
            Regex("""(?:^|[\s：:、，,.\-【(（])(?:简介|感言|单章|推书)(?:$|[\s：:、，,.\-】)）])""")
        )

        private val weakNonStoryTitlePatterns = listOf(
            Regex("""(?:补更|加更|月票|推荐票|感谢|打赏|盟主|白银盟|黄金盟)""")
        )

        private val nonStoryBodyStartPattern = Regex(
            """^(?:由于文章|首先申明|本章节专门用于|看了书评|各位书友|今天请假|抱歉今天|本月总结|求个月票)"""
        )

        private val nonStoryBodyPatterns = listOf(
            Regex("""(?:今天请假|明天恢复|休息一天|身体不舒服|状态不好|更新会晚|更新推迟|卡文|整理大纲|请一天假|请假(?:一天|条)|(?:写不完|码不完|肝不完|更不了|来不及|晚点|推迟).{0,6}请假)"""),
            Regex("""(?:新书已发|新书发布|新书起航|求收藏|求追读|求月票|求推荐票|月票抽奖|中奖名单|感谢大家|谢谢大家|书友群|QQ群|完本感言|完结感言|上架感言|写给书友|书友的一封信|茶话会)""")
        )

        private val revisionChapterOrdinalPattern = Regex(
            """第?[0-9０-９一二两三四五六七八九十百千万]+\s*(?:[-~—–至到]\s*[0-9０-９一二两三四五六七八九十百千万]+\s*)?[章节回]"""
        )
        private val revisionLeadingOrdinalLinePattern = Regex(
            """^第?[0-9０-９一二两三四五六七八九十百千万]+\s*(?:[-~—–至到]\s*[0-9０-９一二两三四五六七八九十百千万]+\s*)?[章节回]\s*[：:、\-\s]"""
        )
        private val revisionItemOrTimestampPattern = Regex(
            """^\s*(?:[0-9０-９]{1,4}[.、:：)\]]|[(\[（][0-9０-９]{1,4}[)\]）]|[-*•]|(?:\d{2,4}[-/.年])?\d{1,2}[-/.月]\d{1,2}日?|\d{1,2}:\d{2})"""
        )
        private val revisionVerbPattern = Regex("""修改|修文|修订|错别字|删改|精修|调整|重写""")

        private val sitePlaceholderPhrasePattern = Regex(
            """(?i)(?:章节内容)?正在手打中[，,。.！!…]*|请稍等片刻[，,。.！!…]*|内容更新后[，,。.！!…]*|(?:请|需要)(?:重新)?刷新页面[，,。.！!…]*|(?:即|才)可获取最新更新[，,。.！!…]*|正在加载(?:章节内容|中)?[，,。.！!…]*|请稍后刷新(?:重试)?[，,。.！!…]*|请(?:启用|开启)\s*javascript[^。\n]*|转码(?:失败|中)[，,。.！!…]*|内容未加载[，,。.！!…]*|404\s*not\s*found"""
        )
        private val antiPiracyBegPattern = Regex(
            """作者君用心创作|起点正版订阅支持|请支持正版订阅"""
        )
        private val bookTitleWrapPattern = Regex("""《[^》]{1,40}》""")
        private val placeholderHeadingLinePattern = Regex(
            """^\s*第[0-9０-９零〇一二两三四五六七八九十百千万]+[章节回篇话][^\n]{0,30}$""",
            RegexOption.MULTILINE
        )
        private val placeholderIgnorableCharsPattern = Regex("""[\s\p{Punct}，。！？、；：“”‘’（）【】《》…—\-·]""")

        private fun normalizeTitle(value: String): String {
            return value
                .replace('\u3000', ' ')
                .replace('\u00a0', ' ')
                .replace(whitespacePattern, " ")
                .trim()
        }

        private fun countNonStoryBodyMetaHits(text: String): Int {
            if (text.isBlank()) return 0
            return nonStoryBodyPatterns.sumOf { pattern ->
                pattern.findAll(text).map { match -> match.value }.distinct().count()
            }
        }

        fun isNumberedChapterTitle(title: String): Boolean {
            val normalized = normalizeTitle(title)
            if (normalized.isEmpty()) return false
            return numberedChapterTitlePatterns.any { pattern -> pattern.containsMatchIn(normalized) }
        }

        fun isAuthorNoteOrMetaChapter(title: String, body: String): Boolean {
            val normalizedTitle = normalizeTitle(title)
            val cleanBody = body.trim()
            val numbered = isNumberedChapterTitle(normalizedTitle)
            if (numbered && explicitNumberedBonusPatterns.any { pattern -> pattern.containsMatchIn(normalizedTitle) }) {
                return true
            }
            if (!numbered && (strongNonStoryTitlePatterns.any { pattern -> pattern.containsMatchIn(normalizedTitle) } ||
                    weakNonStoryTitlePatterns.any { pattern -> pattern.containsMatchIn(normalizedTitle) })
            ) {
                return true
            }
            if (!numbered && nonStoryBodyStartPattern.containsMatchIn(cleanBody)) {
                return true
            }
            return !numbered && countNonStoryBodyMetaHits(cleanBody) >= 3
        }
    }
}
