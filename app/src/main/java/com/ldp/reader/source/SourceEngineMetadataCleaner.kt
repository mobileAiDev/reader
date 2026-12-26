package com.ldp.reader.source

import java.util.Locale

object SourceEngineMetadataCleaner {
    private val brTagRegex = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val paragraphTagRegex = Regex(
        """(?is)</?p(?:\s++[a-z_:][a-z0-9_.:-]*+(?:\s*+=\s*+(?:"[^"]*+"|'[^']*+'|[^\s<>"'`=]++))?)*+\s*+/?>"""
    )
    private val paragraphOpenTagRegex = Regex(
        """(?is)<p(?:\s++[a-z_:][a-z0-9_.:-]*+(?:\s*+=\s*+(?:"[^"]*+"|'[^']*+'|[^\s<>"'`=]++))?)*+\s*+/?>"""
    )
    private val paragraphCloseTagRegex = Regex("""</p\s*>""", RegexOption.IGNORE_CASE)
    private val tagRegex = Regex(
        """(?is)<!--[\s\S]*?-->|<!DOCTYPE\b[^>]*>|</?[a-z][a-z0-9:-]{0,20}(?:\s++[a-z_:][a-z0-9_.:-]*+(?:\s*+=\s*+(?:"[^"]*+"|'[^']*+'|[^\s<>"'`=]++))?)*+\s*+/?>"""
    )
    private val whitespaceRegex = Regex("""\s+""")
    private val nbspEntityRegex = Regex("""(?i)&(?:amp;)?nbsp;?""")
    private val bareNbspRegex = Regex("""(?i)\bnbsp;?\b""")
    private val brokenLgtRegex = Regex("""(?i)&lgt;?""")
    private val entityRegex = Regex("""&(#x[0-9a-fA-F]+|#\d+|[A-Za-z][A-Za-z0-9]+);?""")
    private val introReaderWrapperRegex = Regex("""^\s*手机阅读《[^》]+》.*?全文免费阅读\s*""")
    private val introActionTailRegex = Regex("""\s*(下载地址|加入书架|投推荐票|直达底部).*$""")
    private val introAuthorBookPromoTailRegex = Regex("""\s*[\p{IsHan}A-Za-z0-9_＿·]{1,30}所写的《[^》]{1,80}》\s*$""")
    private val leadingEqualsArtifactRegex = Regex("""^(?:=\s*){2,}""")
    private val leadingReadContentArtifactRegex =
        Regex("""^(?i:read_content(?:_[a-z0-9]+)?\s*\(\s*\)\s*;?\s*)+""")
    private val contentPollutionLineRegex =
        Regex("""(记住.{0,40}全网最快|101\s*看书网|全网最快.{0,40}(小说|小説|看书))""")

    fun cleanIntro(value: String?): String {
        val cleaned = decodeEntities(value.orEmpty())
            .replace(brTagRegex, " ")
            .replace(paragraphTagRegex, " ")
            .replace(tagRegex, " ")
            .replace(Regex("""各位书友.*$"""), "")
            .replace(introReaderWrapperRegex, "")
            .replace(introActionTailRegex, "")
            .replace(introAuthorBookPromoTailRegex, "")
            .normalizeMetadataSpaces()
        if (isInvalidIntroFragment(cleaned)) return ""
        return cleaned
    }

    fun cleanText(value: String?): String {
        return decodeEntities(value.orEmpty())
            .replace(brTagRegex, " ")
            .replace(paragraphTagRegex, " ")
            .replace(tagRegex, " ")
            .normalizeMetadataSpaces()
    }

    fun cleanContent(value: String?): String {
        val deterministicCleaned = decodeEntities(value.orEmpty())
            .replace(brTagRegex, "\n")
            .replace(paragraphCloseTagRegex, "\n")
            .replace(paragraphOpenTagRegex, "\n")
            .replace(tagRegex, "")
            .replace(Regex("""[ \t\x0B\f\r]+"""), " ")
            .lineSequence()
            .map { line -> line.trim().removeLeadingContentArtifacts().trim() }
            .filter { line -> line.isNotBlank() }
            .filterNot { line -> isContentPollutionLine(line) }
            .joinToString("\n")
        if (deterministicCleaned.length < 40 || !SourceEngineV8BgeModelProvider.isProofreadModelBundled()) {
            return deterministicCleaned
        }
        return runCatching {
            SourceEngineV8BgeModelProvider.proofreadChapterCached(deterministicCleaned).text
        }.getOrDefault(deterministicCleaned)
    }

    private fun decodeEntities(value: String): String {
        var result = normalizeBrokenEntities(value)
        repeat(2) {
            result = normalizeBrokenEntities(
                entityRegex.replace(result) { match ->
                    decodeEntity(match.groupValues[1]) ?: match.value
                }
            )
        }
        return result
    }

    private fun normalizeBrokenEntities(value: String): String {
        return value
            .replace('\u00A0', ' ')
            .replace(nbspEntityRegex, " ")
            .replace(brokenLgtRegex, " ")
            .replace(bareNbspRegex, " ")
    }

    private fun decodeEntity(entity: String): String? {
        val normalized = entity.lowercase(Locale.ROOT)
        return when {
            normalized == "nbsp" -> " "
            normalized == "amp" -> "&"
            normalized == "lt" -> "<"
            normalized == "gt" -> ">"
            normalized == "quot" -> "\""
            normalized == "apos" -> "'"
            normalized.startsWith("#x") -> decodeCodePoint(normalized.drop(2), 16)
            normalized.startsWith("#") -> decodeCodePoint(normalized.drop(1), 10)
            else -> null
        }
    }

    private fun decodeCodePoint(value: String, radix: Int): String? {
        val codePoint = value.toIntOrNull(radix) ?: return null
        return runCatching { String(Character.toChars(codePoint)) }.getOrNull()
    }

    private fun String.normalizeMetadataSpaces(): String {
        return replace(whitespaceRegex, " ").trim()
    }

    private fun String.removeLeadingContentArtifacts(): String {
        return replace(leadingEqualsArtifactRegex, "")
            .replace(leadingReadContentArtifactRegex, "")
    }

    private fun isContentPollutionLine(value: String): Boolean {
        return value.length <= 180 && contentPollutionLineRegex.containsMatchIn(value)
    }

    private fun isInvalidIntroFragment(value: String): Boolean {
        if (value.isBlank()) return false
        val normalized = value.lowercase(Locale.ROOT)
        return normalized.contains("meta property") ||
            normalized.contains("og:image") ||
            normalized.contains("content=\"http") ||
            normalized.contains("content='http") ||
            Regex("""^["']?\s*/?\s*>""").containsMatchIn(value)
    }
}
