package com.ldp.reader.sourceengine.legado

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.ldp.reader.sourceengine.model.BookSource
import java.io.StringReader
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

class LegadoUrlBuilder {
    fun buildRequest(source: BookSource, rawSearchUrl: String, keyword: String, page: Int): HttpRequest {
        val cleanedRawUrl = stripExecutableUrlSuffix(rawSearchUrl)
        val parsed = parseUrlConfig(cleanedRawUrl, page)
        val method = parsed.config?.getStringCaseInsensitive("method")?.uppercase(Locale.ROOT) ?: "GET"
        val configuredCharset = parsed.config?.getStringCaseInsensitive("charset")?.trim()?.takeIf { it.isNotEmpty() }
        val encodingCharset = configuredCharset
            ?: if (URL_GB_CHARSET_HINT.containsMatchIn(parsed.url)) "GB18030" else null
        val headers = mergeHeadersCaseInsensitive(source.headers, parsed.config.headers())
        val explicitContentType = headers.entries
            .firstOrNull { (name, _) -> name.equals("Content-Type", ignoreCase = true) }
            ?.value
        val isExplicitFormEncoded =
            explicitContentType?.contains("application/x-www-form-urlencoded", ignoreCase = true) == true
        val rawBody = parsed.config?.getBodyString()
        val renderBodyAsJson = rawBody != null && !isExplicitFormEncoded && isJsonPayload(rawBody)
        val originUrl = source.cleanOriginUrl()
        val body = rawBody?.let {
            renderCommonTemplate(it, keyword, page, encodingCharset, jsonMode = renderBodyAsJson, originUrl = originUrl)
        }
        if (body != null && isJsonPayload(body) && explicitContentType.isNullOrBlank()) {
            putHeaderCaseInsensitive(headers, "Content-Type", JSON_CONTENT_TYPE)
        }
        val renderedUrl = renderCommonTemplate(
            parsed.url,
            keyword,
            page,
            encodingCharset,
            jsonMode = false,
            originUrl = originUrl
        )
        val url = resolveUrl(source.baseUrl(), renderedUrl)
        return HttpRequest(
            url = url,
            method = method,
            headers = headers,
            body = body,
            charset = configuredCharset
        )
    }

    fun buildConfiguredRequest(source: BookSource, rawUrl: String): HttpRequest {
        val cleanedRawUrl = stripExecutableUrlSuffix(rawUrl)
        val parsed = parseUrlConfig(cleanedRawUrl)
        val method = parsed.config?.getStringCaseInsensitive("method")?.uppercase(Locale.ROOT) ?: "GET"
        val charset = parsed.config?.getStringCaseInsensitive("charset")?.trim()?.takeIf { it.isNotEmpty() }
        val headers = mergeHeadersCaseInsensitive(source.headers, parsed.config.headers())
        val body = parsed.config?.getBodyString()
        val hasContentType = headers.keys.any { name -> name.equals("Content-Type", ignoreCase = true) }
        if (body != null && isJsonPayload(body) && !hasContentType) {
            putHeaderCaseInsensitive(headers, "Content-Type", JSON_CONTENT_TYPE)
        }
        val url = resolveUrl(source.baseUrl(), parsed.url)
        return HttpRequest(
            url = url,
            method = method,
            headers = headers,
            body = body,
            charset = charset
        )
    }

    fun resolveUrl(baseUrl: String, url: String): String {
        val cleanUrl = stripExecutableUrlSuffix(url).trim()
        if (cleanUrl.isBlank()) return ""
        if (cleanUrl.startsWith("javascript:", ignoreCase = true) ||
            cleanUrl.startsWith("data:", ignoreCase = true) ||
            cleanUrl.startsWith("about:", ignoreCase = true)
        ) {
            return cleanUrl
        }

        // Preserve HTTP request options (e.g. POST tocUrl), while stripping client-only hints like {"webView": true}
        if (cleanUrl.endsWith("}")) {
            val parsed = parseUrlConfig(cleanUrl)
            if (parsed.config != null) {
                val resolvedTarget = resolveBareUrl(baseUrl, parsed.url.trim())
                if (resolvedTarget.isBlank()) return ""
                return if (parsed.config.hasHttpRequestDirectives() && parsed.rawConfigText != null) {
                    "$resolvedTarget,${parsed.rawConfigText}"
                } else {
                    resolvedTarget
                }
            }
        }

        return resolveBareUrl(baseUrl, cleanUrl)
    }

    private fun resolveBareUrl(baseUrl: String, cleanUrl: String): String {
        if (cleanUrl.isBlank()) return ""
        val sanitizedUrl = sanitizeRawUrlWhitespace(cleanUrl)
        if (sanitizedUrl.startsWith("http://", ignoreCase = true) ||
            sanitizedUrl.startsWith("https://", ignoreCase = true)
        ) {
            return normalizeSchemeCase(sanitizedUrl)
        }
        val trimmedBase = sanitizeRawUrlWhitespace(baseUrl.trim())
        if (trimmedBase.isBlank()) return sanitizedUrl
        if (sanitizedUrl.startsWith("//")) {
            val scheme = trimmedBase.substringBefore("://", missingDelimiterValue = "https").lowercase(Locale.ROOT)
            return "$scheme:$sanitizedUrl"
        }

        val normalizedBase = ensureBaseHasPath(normalizeSchemeCase(trimmedBase))
        if (sanitizedUrl.startsWith("?")) {
            val baseWithoutQueryOrFragment = normalizedBase.substringBefore('#').substringBefore('?')
            return "$baseWithoutQueryOrFragment$sanitizedUrl"
        }
        runCatching {
            return URL(URL(normalizedBase), sanitizedUrl).toString()
        }
        return runCatching {
            URI(normalizedBase).resolve(sanitizedUrl).toString()
        }.getOrElse {
            if (sanitizedUrl.startsWith("/")) {
                val origin = extractOrigin(normalizedBase)
                if (origin.isNotEmpty()) "$origin$sanitizedUrl" else sanitizedUrl
            } else {
                val dir = normalizedBase.substringBefore('#').substringBefore('?')
                val prefix = if (dir.endsWith("/")) dir else dir.substringBeforeLast('/', missingDelimiterValue = dir) + "/"
                "$prefix$sanitizedUrl"
            }
        }
    }

    private fun normalizeSchemeCase(raw: String): String {
        return when {
            raw.startsWith("HTTP://", ignoreCase = true) && !raw.startsWith("http://") ->
                "http://" + raw.substring(7)
            raw.startsWith("HTTPS://", ignoreCase = true) && !raw.startsWith("https://") ->
                "https://" + raw.substring(8)
            else -> raw
        }
    }

    private fun ensureBaseHasPath(base: String): String {
        val schemeIdx = base.indexOf("://")
        if (schemeIdx < 0) return base
        val afterAuthority = base.indexOf('/', schemeIdx + 3)
        val queryOrHash = base.indexOfAny(charArrayOf('?', '#'), schemeIdx + 3)
        return when {
            afterAuthority >= 0 -> base
            queryOrHash >= 0 -> base.substring(0, queryOrHash) + "/" + base.substring(queryOrHash)
            else -> "$base/"
        }
    }

    private fun extractOrigin(base: String): String {
        val schemeIdx = base.indexOf("://")
        if (schemeIdx < 0) return ""
        val slashIdx = base.indexOf('/', schemeIdx + 3)
        return if (slashIdx >= 0) base.substring(0, slashIdx) else base
    }

    private fun sanitizeRawUrlWhitespace(raw: String): String {
        if (' ' !in raw && '\n' !in raw && '\r' !in raw && '\t' !in raw) return raw
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                ' ' -> out.append("%20")
                '\r', '\n', '\t' -> Unit
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun stripExecutableUrlSuffix(raw: String): String {
        if (!raw.contains("@js:", ignoreCase = true) && !raw.contains("<js>", ignoreCase = true)) {
            return raw
        }
        val trimmed = raw.trim()
        if (trimmed.startsWith("@js:", ignoreCase = true)) {
            return extractLiteralUrlFromScript(trimmed.substringAfter(":"))
        }
        if (trimmed.startsWith("<js>", ignoreCase = true)) {
            val afterClose = trimmed.substringAfter("</js>", missingDelimiterValue = "").trim()
            if (afterClose.isNotEmpty() && !afterClose.startsWith("<js>", ignoreCase = true)) {
                return stripExecutableUrlSuffix(afterClose)
            }
            val body = trimmed.substringAfter("<js>").substringBefore("</js>")
            return extractLiteralUrlFromScript(body)
        }
        var cut = raw.length
        val jsIdx = raw.indexOf("@js:", ignoreCase = true)
        if (jsIdx >= 0) cut = minOf(cut, jsIdx)
        val tagIdx = raw.indexOf("<js>", ignoreCase = true)
        if (tagIdx >= 0) cut = minOf(cut, tagIdx)
        return raw.substring(0, cut).trim()
    }

    private fun extractLiteralUrlFromScript(script: String): String {
        BACKTICK_LITERAL_REGEX.find(script)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotEmpty() && !it.startsWith("{") }
            ?.let { return it }
        return ""
    }

    private fun renderCommonTemplate(
        raw: String,
        keyword: String,
        page: Int,
        charset: String?,
        jsonMode: Boolean = false,
        originUrl: String = ""
    ): String {
        val pageResolved = renderPageTemplates(resolvePageConditionals(raw, page), page)
        if (!pageResolved.contains("{{")) return pageResolved

        val encodedKey = urlEncode(keyword, charset)
        val traditionalKey = simplifiedToTraditional(keyword)
        val encodedTraditionalKey = urlEncode(traditionalKey, charset)
        val simplifiedKey = traditionalToSimplified(keyword)
        val encodedSimplifiedKey = urlEncode(simplifiedKey, charset)
        val plainOrEncodedKey = if (jsonMode) escapeJsonString(keyword) else encodedKey
        val plainOrEncodedTraditional = if (jsonMode) escapeJsonString(traditionalKey) else encodedTraditionalKey
        val plainOrEncodedSimplified = if (jsonMode) escapeJsonString(simplifiedKey) else encodedSimplifiedKey

        return FULL_TEMPLATE_REGEX.replace(pageResolved) { match ->
            val expr = match.groupValues[1].trim()
            when {
                expr == "key" -> plainOrEncodedKey
                expr == "page" -> page.toString()
                expr == "baseUrl" ||
                    expr.equals("source.getKey()", ignoreCase = true) ||
                    expr.equals("source.key", ignoreCase = true) ||
                    expr.equals("source.bookSourceUrl", ignoreCase = true) ||
                    expr == "getUrl()" ||
                    SOURCE_KEY_MATCH_ORIGIN_REGEX.matches(expr) -> originUrl
                JAVA_S2T_KEY_REGEX.matches(expr) -> plainOrEncodedTraditional
                JAVA_T2S_KEY_REGEX.matches(expr) -> plainOrEncodedSimplified
                JAVA_PUT_KEY_REGEX.matches(expr) -> plainOrEncodedKey
                DATE_NOW_MS_REGEX.matches(expr) -> System.currentTimeMillis().toString()
                DATE_NOW_SEC_REGEX.matches(expr) -> (System.currentTimeMillis() / 1000L).toString()
                COOKIE_CLEAR_AND_RETURN_ORIGIN_REGEX.matches(expr) -> originUrl
                COOKIE_CLEAR_SIDE_EFFECT_REGEX.matches(expr) -> ""
                else -> {
                    val encMatch = ENCODE_URI_KEY_REGEX.matchEntire(expr)
                    if (encMatch != null) {
                        val variant = encMatch.groupValues[1].lowercase(Locale.ROOT)
                        val explicitCharset = encMatch.groupValues[2].takeIf { it.isNotEmpty() } ?: charset
                        val targetKey = when (variant) {
                            "s2t" -> traditionalKey
                            "t2s" -> simplifiedKey
                            else -> keyword
                        }
                        if (explicitCharset != null && !explicitCharset.equals(charset, ignoreCase = true)) {
                            urlEncode(targetKey, explicitCharset)
                        } else {
                            when (variant) {
                                "s2t" -> encodedTraditionalKey
                                "t2s" -> encodedSimplifiedKey
                                else -> encodedKey
                            }
                        }
                    } else if (PAGE_ARITHMETIC_EXPR_REGEX.matches(expr)) {
                        val numericExpr = PAGE_TOKEN_REGEX.replace(expr, page.toString())
                        evaluateIntegerExpression(numericExpr)?.toString() ?: match.value
                    } else {
                        match.value
                    }
                }
            }
        }
    }

    private fun resolvePageConditionals(raw: String, page: Int): String {
        if ('<' !in raw || ',' !in raw || '>' !in raw) return raw
        val out = StringBuilder(raw.length)
        var templateDepth = 0
        var index = 0
        while (index < raw.length) {
            when {
                raw.startsWith("{{", index) -> {
                    templateDepth++
                    out.append("{{")
                    index += 2
                }
                raw.startsWith("}}", index) && templateDepth > 0 -> {
                    templateDepth--
                    out.append("}}")
                    index += 2
                }
                raw[index] == '<' && templateDepth == 0 -> {
                    val conditional = scanPageConditional(raw, index)
                    if (conditional != null) {
                        out.append(if (page <= 1) conditional.firstPart else conditional.nextPart)
                        index = conditional.endExclusive
                    } else {
                        out.append('<')
                        index++
                    }
                }
                else -> {
                    out.append(raw[index])
                    index++
                }
            }
        }
        return out.toString()
    }

    private fun scanPageConditional(raw: String, openIndex: Int): PageConditionalSpan? {
        var innerTemplateDepth = 0
        var commaIndex = -1
        var cursor = openIndex + 1
        while (cursor < raw.length) {
            when {
                raw.startsWith("{{", cursor) -> {
                    innerTemplateDepth++
                    cursor += 2
                }
                raw.startsWith("}}", cursor) && innerTemplateDepth > 0 -> {
                    innerTemplateDepth--
                    cursor += 2
                }
                innerTemplateDepth == 0 && raw[cursor] == '<' -> return null
                innerTemplateDepth == 0 && raw[cursor] == ',' && commaIndex < 0 -> {
                    commaIndex = cursor
                    cursor++
                }
                innerTemplateDepth == 0 && raw[cursor] == '>' -> {
                    if (commaIndex < 0) return null
                    return PageConditionalSpan(
                        firstPart = raw.substring(openIndex + 1, commaIndex),
                        nextPart = raw.substring(commaIndex + 1, cursor),
                        endExclusive = cursor + 1
                    )
                }
                else -> cursor++
            }
        }
        return null
    }

    private fun renderPageTemplates(raw: String, page: Int): String {
        if (!raw.contains("{{") || !raw.contains("page")) return raw
        return SIMPLE_TEMPLATE_REGEX.replace(raw) { match ->
            val expr = match.groupValues[1].trim()
            if (expr == "page") {
                page.toString()
            } else if (PAGE_ARITHMETIC_EXPR_REGEX.matches(expr)) {
                val numericExpr = PAGE_TOKEN_REGEX.replace(expr, page.toString())
                evaluateIntegerExpression(numericExpr)?.toString() ?: match.value
            } else {
                match.value
            }
        }
    }

    private fun evaluateIntegerExpression(expression: String): Long? {
        val parser = IntExpressionParser(expression)
        val result = parser.parseExpression() ?: return null
        return if (parser.isAtEnd()) result else null
    }

    private fun urlEncode(value: String, charset: String?): String {
        val resolvedCharset = HttpCharsetSupport.parseCharsetOrNull(charset) ?: Charsets.UTF_8
        return runCatching {
            URLEncoder.encode(value, resolvedCharset.name())
        }.getOrElse {
            URLEncoder.encode(value, "UTF-8")
        }
    }

    private fun escapeJsonString(value: String): String {
        val out = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '\\' -> out.append("\\\\")
                '"' -> out.append("\\\"")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun isJsonPayload(value: String): Boolean {
        val trimmed = value.trimStart()
        return trimmed.startsWith("{") || trimmed.startsWith("[")
    }

    private fun parseUrlConfig(raw: String, page: Int = 1): ParsedUrl {
        val value = raw.trim()
        if (!value.endsWith("}")) {
            return ParsedUrl(value, null, null)
        }
        var templateDepth = 0
        var angleDepth = 0
        var index = 0
        while (index < value.length) {
            when {
                value.startsWith("{{", index) -> {
                    templateDepth++
                    index += 2
                    continue
                }
                value.startsWith("}}", index) && templateDepth > 0 -> {
                    templateDepth--
                    index += 2
                    continue
                }
                templateDepth == 0 && value[index] == '<' -> angleDepth++
                templateDepth == 0 && value[index] == '>' && angleDepth > 0 -> angleDepth--
                templateDepth == 0 && angleDepth == 0 && value[index] == ',' -> {
                    var braceStart = index + 1
                    while (braceStart < value.length && value[braceStart].isWhitespace()) {
                        braceStart++
                    }
                    if (braceStart < value.length &&
                        value[braceStart] == '{' &&
                        !value.startsWith("{{", braceStart)
                    ) {
                        val configText = value.substring(braceStart).trim()
                        val resolvedConfigText = renderPageTemplates(resolvePageConditionals(configText, page), page)
                        val config = tryParseStrictConfigObject(configText)
                            ?: tryParseStrictConfigObject(resolvedConfigText)
                            ?: tryParseLenientConfigObject(resolvedConfigText)
                            ?: tryParseLenientConfigObject(configText)
                        if (config != null) {
                            return ParsedUrl(value.substring(0, index), config, configText)
                        }
                    }
                }
            }
            index++
        }
        return ParsedUrl(value, null, null)
    }

    private fun tryParseStrictConfigObject(rawConfig: String): JsonObject? {
        return runCatching {
            JsonParser.parseString(rawConfig).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull()
    }

    private fun tryParseLenientConfigObject(rawConfig: String): JsonObject? {
        val prepared = sanitizeLenientConfigJson(rawConfig)
        return runCatching {
            val reader = JsonReader(StringReader(prepared)).apply { isLenient = true }
            val parsed = JsonParser.parseReader(reader)
            parsed.takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull()
    }

    private fun sanitizeLenientConfigJson(raw: String): String {
        // Normalize curly typographic quotes occasionally found in webView options (e.g. {webView:“true”})
        var text = raw
            .replace('“', '"')
            .replace('”', '"')
        // Temporarily quote bare {{...}} values after ':' (e.g. {"keyword":{{key}},"page":{{page}}})
        if (text.contains("{{")) {
            text = UNQUOTED_JSON_TEMPLATE_VALUE_REGEX.replace(text) { m ->
                val prefix = m.groupValues[1]
                val inner = m.groupValues[2].replace("\"", "\\\"")
                "$prefix\"$TEMPLATE_PLACEHOLDER_PREFIX$inner$TEMPLATE_PLACEHOLDER_SUFFIX\""
            }
        }
        // Escape literal raw newlines/CR inside single- or double-quoted JSON strings
        val out = StringBuilder(text.length)
        var quote = '\u0000'
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (quote != '\u0000') {
                when {
                    ch == '\\' && i + 1 < text.length -> {
                        out.append(ch).append(text[i + 1])
                        i += 2
                        continue
                    }
                    ch == quote -> {
                        quote = '\u0000'
                        out.append(ch)
                    }
                    ch == '\n' -> out.append("\\n")
                    ch == '\r' -> Unit
                    else -> out.append(ch)
                }
            } else {
                if (ch == '"' || ch == '\'') {
                    quote = ch
                }
                out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    private fun mergeHeadersCaseInsensitive(
        base: Map<String, String>,
        overrides: Map<String, String>
    ): LinkedHashMap<String, String> {
        val merged = LinkedHashMap<String, String>()
        base.forEach { (k, v) -> putHeaderCaseInsensitive(merged, k, v) }
        overrides.forEach { (k, v) -> putHeaderCaseInsensitive(merged, k, v) }
        return merged
    }

    private fun putHeaderCaseInsensitive(map: MutableMap<String, String>, name: String, value: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return
        val existingKey = map.keys.firstOrNull { it.equals(cleanName, ignoreCase = true) }
        if (existingKey != null && existingKey != cleanName) {
            map.remove(existingKey)
        }
        map[cleanName] = value
    }

    private fun JsonObject.findEntryCaseInsensitive(name: String): JsonElement? {
        get(name)?.let { return it }
        return entrySet().firstOrNull { (k, _) -> k.equals(name, ignoreCase = true) }?.value
    }

    private fun JsonObject.getStringCaseInsensitive(name: String): String? {
        val value = findEntryCaseInsensitive(name) ?: return null
        return if (value.isJsonPrimitive) restoreTemplatePlaceholders(value.asString) else null
    }

    private fun JsonObject.getBodyString(): String? {
        val value = findEntryCaseInsensitive("body") ?: return null
        val raw = when {
            value.isJsonNull -> null
            value.isJsonPrimitive -> value.asString
            value.isJsonObject || value.isJsonArray -> value.toString()
            else -> null
        }
        return raw?.let(::restoreTemplatePlaceholders)
    }

    private fun restoreTemplatePlaceholders(value: String): String {
        if (!value.contains(TEMPLATE_PLACEHOLDER_PREFIX)) return value
        return RESTORE_PLACEHOLDER_REGEX.replace(value) { m ->
            "{{${m.groupValues[1]}}}"
        }
    }

    private fun JsonObject?.headers(): Map<String, String> {
        if (this == null) return emptyMap()
        val result = LinkedHashMap<String, String>()
        // Support top-level header shortcuts occasionally placed directly on URL config object
        for (topHeader in TOP_LEVEL_HEADER_SHORTCUTS) {
            getStringCaseInsensitive(topHeader)?.takeIf { it.isNotEmpty() }?.let { v ->
                putHeaderCaseInsensitive(result, canonicalHeaderName(topHeader), v)
            }
        }
        val headersObj = findEntryCaseInsensitive("headers")?.takeIf { it.isJsonObject }?.asJsonObject
        headersObj?.entrySet()
            ?.filter { (_, value) -> value.isJsonPrimitive }
            ?.forEach { (name, value) ->
                putHeaderCaseInsensitive(result, name, restoreTemplatePlaceholders(value.asString))
            }
        return result
    }

    private fun canonicalHeaderName(name: String): String {
        return when (name.lowercase(Locale.ROOT)) {
            "referer" -> "Referer"
            "user-agent" -> "User-Agent"
            "content-type" -> "Content-Type"
            "cookie" -> "Cookie"
            else -> name
        }
    }

    private fun JsonObject.hasHttpRequestDirectives(): Boolean {
        val method = getStringCaseInsensitive("method")?.uppercase(Locale.ROOT)
        if (method != null && method != "GET") return true
        if (getBodyString() != null) return true
        if (!getStringCaseInsensitive("charset").isNullOrBlank()) return true
        if (headers().isNotEmpty()) return true
        return false
    }

    private fun BookSource.cleanOriginUrl(): String {
        return sourceUrl.substringBefore("##").substringBefore("#").trim().trimEnd('/')
    }

    private fun BookSource.baseUrl(): String {
        return sourceUrl.substringBefore("##").substringBefore("#").trim().let { base ->
            if (base.endsWith("/")) base else "$base/"
        }
    }

    private fun simplifiedToTraditional(value: String): String {
        return value.map { char -> SIMPLIFIED_TO_TRADITIONAL[char] ?: char }.joinToString("")
    }

    private fun traditionalToSimplified(value: String): String {
        return value.map { char -> TRADITIONAL_TO_SIMPLIFIED[char] ?: char }.joinToString("")
    }

    private data class ParsedUrl(
        val url: String,
        val config: JsonObject?,
        val rawConfigText: String?
    )

    private data class PageConditionalSpan(
        val firstPart: String,
        val nextPart: String,
        val endExclusive: Int
    )

    private class IntExpressionParser(private val input: String) {
        private var pos = 0

        fun isAtEnd(): Boolean {
            skipWhitespace()
            return pos == input.length
        }

        fun parseExpression(): Long? {
            var left = parseTerm() ?: return null
            while (true) {
                skipWhitespace()
                val op = peek()
                if (op != '+' && op != '-') break
                pos++
                val right = parseTerm() ?: return null
                left = if (op == '+') left + right else left - right
            }
            return left
        }

        private fun parseTerm(): Long? {
            var left = parseUnary() ?: return null
            while (true) {
                skipWhitespace()
                val op = peek()
                if (op != '*' && op != '/' && op != '%') break
                pos++
                val right = parseUnary() ?: return null
                left = when (op) {
                    '*' -> left * right
                    '/' -> if (right == 0L) return null else left / right
                    else -> if (right == 0L) return null else left % right
                }
            }
            return left
        }

        private fun parseUnary(): Long? {
            skipWhitespace()
            return when (peek()) {
                '+' -> {
                    pos++
                    parseUnary()
                }
                '-' -> {
                    pos++
                    parseUnary()?.let { -it }
                }
                else -> parsePrimary()
            }
        }

        private fun parsePrimary(): Long? {
            skipWhitespace()
            if (peek() == '(') {
                pos++
                val inner = parseExpression() ?: return null
                skipWhitespace()
                if (peek() != ')') return null
                pos++
                return inner
            }
            val start = pos
            while (pos < input.length && input[pos].isDigit()) {
                pos++
            }
            if (pos == start) return null
            return input.substring(start, pos).toLongOrNull()
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) {
                pos++
            }
        }

        private fun peek(): Char = if (pos < input.length) input[pos] else '\u0000'
    }

    companion object {
        private const val JSON_CONTENT_TYPE = "application/json; charset=UTF-8"
        private const val TEMPLATE_PLACEHOLDER_PREFIX = "__LEGADO_TPL_OPEN__"
        private const val TEMPLATE_PLACEHOLDER_SUFFIX = "__LEGADO_TPL_CLOSE__"
        private val TOP_LEVEL_HEADER_SHORTCUTS = listOf("referer", "user-agent", "content-type", "cookie")
        private val SIMPLE_TEMPLATE_REGEX = Regex("""\{\{([^{}]+)\}\}""")
        private val FULL_TEMPLATE_REGEX = Regex("""\{\{([\s\S]+?)\}\}""")
        private val BACKTICK_LITERAL_REGEX = Regex("""`([^`]+)`""")
        private val UNQUOTED_JSON_TEMPLATE_VALUE_REGEX =
            Regex("""(:\s*)\{\{\s*([^{}]+?)\s*\}\}""")
        private val RESTORE_PLACEHOLDER_REGEX =
            Regex("""__LEGADO_TPL_OPEN__([\s\S]*?)__LEGADO_TPL_CLOSE__""")
        private val JAVA_S2T_KEY_REGEX = Regex("""^(?:java\.)?s2t\(\s*key\s*\)$""")
        private val JAVA_T2S_KEY_REGEX = Regex("""^(?:java\.)?t2s\(\s*key\s*\)$""")
        private val JAVA_PUT_KEY_REGEX = Regex("""^java\.put\(\s*['"][^'"]+['"]\s*,\s*key\s*\)$""")
        private val ENCODE_URI_KEY_REGEX = Regex(
            """^(?:java\.)?encodeURI(?:Component)?\(\s*(?:java\.(s2t|t2s)\(\s*key\s*\)|key)\s*(?:,\s*['"]([^'"]+)['"]\s*)?\)$"""
        )
        private val DATE_NOW_MS_REGEX = Regex("""^(?:Date\.now\(\)|new\s+Date\(\)\.getTime\(\))$""")
        private val DATE_NOW_SEC_REGEX =
            Regex("""^Math\.(?:round|floor|trunc)\(\s*(?:new\s+Date\(\)|Date\.now\(\))\s*/\s*1000\s*\)$""")
        private val SOURCE_KEY_MATCH_ORIGIN_REGEX = Regex(
            """^source\.(?:getKey\(\)|key|bookSourceUrl)\.match\(/[\s\S]+?/\)\[\d+]$""",
            RegexOption.IGNORE_CASE
        )
        private val COOKIE_CLEAR_AND_RETURN_ORIGIN_REGEX = Regex(
            """^\s*(?:let\s+|var\s+)?([A-Za-z_]\w*)\s*=\s*source\.(?:getKey\(\)|key|bookSourceUrl)(?:\.match\(/[\s\S]+?/\)\[\d+])?\s*;?\s*cookie\.removeCookie\(\s*\1\s*\)\s*;\s*\1\s*;?\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val COOKIE_CLEAR_SIDE_EFFECT_REGEX = Regex(
            """^\s*(?:(?:let\s+|var\s+)?[A-Za-z_]\w*\s*=\s*[^;]+\s*;?\s*)?cookie\.removeCookie\([^;]*\)\s*;?\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val PAGE_TOKEN_REGEX = Regex("""\bpage\b""")
        private val PAGE_ARITHMETIC_EXPR_REGEX = Regex(
            """^[0-9+\-*/%()\s]*(?:page)[0-9+\-*/%()\s]*(?:(?:page)[0-9+\-*/%()\s]*)*$"""
        )
        private val URL_GB_CHARSET_HINT = Regex(
            """(?i)(?:^|[?&;])(?:ie|charset|enc|encode)\s*=\s*(?:gbk|gb2312|gb18030)(?:$|[&#;\s])"""
        )
        private val SIMPLIFIED_TO_TRADITIONAL = mapOf(
            '万' to '萬',
            '长' to '長',
            '青' to '青',
            '剑' to '劍',
            '来' to '來',
            '书' to '書',
            '仙' to '仙',
            '界' to '界',
            '修' to '修',
            '我' to '我',
            '在' to '在',
            '诚' to '誠',
            '为' to '為',
            '云' to '雲',
            '医' to '醫',
            '龙' to '龍',
            '阶' to '階',
            '参' to '參',
            '虫' to '蟲',
            '现' to '現',
            '无' to '無',
            '情' to '情',
            '后' to '後'
        )
        private val TRADITIONAL_TO_SIMPLIFIED = SIMPLIFIED_TO_TRADITIONAL.entries.associate { (simple, traditional) ->
            traditional to simple
        }
    }
}
