package com.ldp.reader.sourceengine.legado

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements

private class SynchronizedAccessOrderLruCache<K, V>(
    maxEntries: Int
) {
    private val values = object : LinkedHashMap<K, V>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
            return size > maxEntries
        }
    }

    fun getOrCreate(key: K, create: (K) -> V): V = synchronized(values) {
        values[key] ?: create(key).also { value -> values[key] = value }
    }
}

internal fun interface LegadoRuleEvaluatorWorkProbe {
    fun onRuleCompiled(kind: String, rule: String)
}

class LegadoRuleEvaluator private constructor(
    private val urlBuilder: LegadoUrlBuilder = LegadoUrlBuilder(),
    private val jsonPath: JsonPathLite = JsonPathLite(),
    private val workProbe: LegadoRuleEvaluatorWorkProbe?
) {
    constructor(
        urlBuilder: LegadoUrlBuilder = LegadoUrlBuilder(),
        jsonPath: JsonPathLite = JsonPathLite()
    ) : this(urlBuilder, jsonPath, null)

    internal constructor(workProbe: LegadoRuleEvaluatorWorkProbe) : this(
        LegadoUrlBuilder(),
        JsonPathLite(),
        workProbe
    )

    private val selectorCache = SynchronizedAccessOrderLruCache<String, ParsedSelector>(RULE_CACHE_MAX_ENTRIES)
    private val filterRegexCache = SynchronizedAccessOrderLruCache<String, Regex>(RULE_CACHE_MAX_ENTRIES)

    fun parseBody(body: String, baseUrl: String): BodyContext {
        val trimmed = body.trimStart()
        return if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            BodyContext(json = JsonParser.parseString(body), document = null, baseUrl = baseUrl)
        } else {
            BodyContext(json = null, document = Jsoup.parse(body, baseUrl), baseUrl = baseUrl)
        }
    }

    fun list(rule: String?, context: BodyContext): List<RuleNode> {
        val cleanRule = normalizeRulePrefix(cleanExecutableSuffix(rule))
        if (cleanRule.isBlank()) return emptyList()
        splitFallbackCandidates(cleanRule)
            .takeIf { it.size > 1 }
            ?.forEach { candidate ->
                val nodes = list(candidate, context)
                if (nodes.isNotEmpty()) return nodes
            }
        if (context.json != null && isJsonPathLike(cleanRule)) {
            return jsonPath.select(context.json, normalizeJsonPath(cleanRule))
                .flatMap { selected ->
                    if (selected.isJsonArray) selected.asJsonArray.toList() else listOf(selected)
                }
                .map { RuleNode(json = it, element = null, baseUrl = context.baseUrl, variables = context.variables) }
        }
        if (context.json == null && isStrictJsonPath(cleanRule)) return emptyList()
        val document = context.document ?: return emptyList()
        return selectElementChain(listOf(document), cleanRule)
            .map { RuleNode(json = null, element = it, baseUrl = context.baseUrl, variables = context.variables) }
    }

    fun string(rule: String?, node: RuleNode): String {
        var cleanRule = normalizeRulePrefix(cleanExecutableSuffix(rule))
        if (cleanRule.isBlank()) return ""
        splitFallbackCandidates(cleanRule).forEach { candidate ->
            val value = evaluateSingle(candidate, node)
            if (value.isNotBlank()) return value
        }
        return evaluateSingle(cleanRule, node)
    }

    fun resolveUrl(baseUrl: String, url: String): String {
        return urlBuilder.resolveUrl(baseUrl, url)
    }

    private fun evaluateSingle(rule: String, node: RuleNode): String {
        val variableRendered = renderStoredVariables(rule.trim(), node)
        val (valueRule, putRule) = splitPutSuffix(variableRendered)
        if (valueRule.startsWith("@put:")) {
            applyPutRule(valueRule, node)
            return ""
        }
        if (valueRule.startsWith("@get:")) {
            return readStoredVariable(valueRule, node)
        }
        val templateRendered = renderTemplate(valueRule, node)
        val filterParts = if (templateRendered.contains(FILTER_SEPARATOR)) {
            workProbe?.onRuleCompiled("filter-split", templateRendered)
            templateRendered.split(FILTER_SEPARATOR)
        } else {
            null
        }
        val baseRule = filterParts?.first() ?: templateRendered
        val baseValue = when {
            templateRendered != valueRule.trim() -> baseRule
            baseRule.contains("&&") -> evaluateCombinedRule(baseRule, node)
            normalizeRulePrefix(baseRule).startsWith("$") && node.json != null -> {
                jsonPath.readString(node.json, normalizeRulePrefix(baseRule))
            }
            node.json != null && isJsonPathLike(baseRule) -> {
                jsonPath.readString(node.json, normalizeJsonPath(baseRule))
            }
            node.element != null -> evaluateElementRule(baseRule, node.element)
            else -> ""
        }
        putRule?.let { applyPutRule(it, node) }
        return filterParts
            ?.let { parts -> applyFilters(baseValue, parts.drop(1)) }
            ?: baseValue.trim()
    }

    private fun splitFallbackCandidates(rule: String): List<String> {
        val candidates = ArrayList<String>()
        var templateDepth = 0
        var start = 0
        var index = 0
        while (index < rule.length) {
            when {
                rule.startsWith("{{", index) -> {
                    templateDepth += 1
                    index += 2
                }
                rule.startsWith("}}", index) && templateDepth > 0 -> {
                    templateDepth -= 1
                    index += 2
                }
                rule.startsWith("||", index) && templateDepth == 0 -> {
                    candidates.add(rule.substring(start, index))
                    index += 2
                    start = index
                }
                else -> index += 1
            }
        }
        candidates.add(rule.substring(start))
        return candidates
    }

    private fun evaluateCombinedRule(rule: String, node: RuleNode): String {
        return rule.split("&&")
            .map { evaluateSingle(it, node) }
            .filter { it.isNotBlank() }
            .joinToString(" ")
    }

    private fun renderTemplate(rule: String, node: RuleNode): String {
        if (!rule.contains(TEMPLATE_MARKER)) return rule
        workProbe?.onRuleCompiled("template-scan", rule)
        return TEMPLATE.replace(rule) { match ->
            val inner = match.groupValues[1].trim()
            when {
                inner.startsWith("@@") -> string(inner.removePrefix("@@"), node)
                inner.startsWith("$") && node.json != null -> readJsonTemplateValue(inner, node)
                inner == "baseUrl" -> node.baseUrl
                inner.startsWith("baseUrl.match") -> evaluateBaseUrlMatch(inner, node.baseUrl)
                inner.startsWith("java.get") -> evaluateJavaGet(inner, node)
                inner.startsWith("String(book.getVariable") -> evaluateBookVariableDefault(inner, node)
                inner.contains("java.put") -> evaluateTemplateScript(inner, node)
                else -> ""
            }
        }
    }

    private fun readJsonTemplateValue(expression: String, node: RuleNode): String {
        splitFallbackCandidates(expression).forEach { candidate ->
            val value = jsonPath.readString(node.json ?: return "", normalizeJsonPath(candidate))
            if (value.isNotBlank()) return value
        }
        return ""
    }

    private fun renderStoredVariables(rule: String, node: RuleNode): String {
        if (!rule.contains(STORED_VARIABLE_MARKER)) return rule
        workProbe?.onRuleCompiled("stored-variable-scan", rule)
        return STORED_VARIABLE.replace(rule) { match ->
            node.variables[match.groupValues[1].trim()].orEmpty()
        }
    }

    private fun applyPutRule(rule: String, node: RuleNode) {
        val body = rule.substringAfter("@put:{", missingDelimiterValue = "")
            .substringBeforeLast("}")
        PUT_ENTRY.findAll(body).forEach { match ->
            val key = match.groupValues[1]
            val valueRule = match.groupValues[2].ifBlank { match.groupValues[3].trim() }
            node.variables[key] = evaluateSingle(valueRule, node)
        }
    }

    private fun readStoredVariable(rule: String, node: RuleNode): String {
        val key = STORED_VARIABLE.find(rule)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        return node.variables[key].orEmpty()
    }

    private fun splitPutSuffix(rule: String): Pair<String, String?> {
        val markerIndex = rule.indexOf("@put:{")
        if (markerIndex < 0) return rule to null
        return rule.substring(0, markerIndex).trim() to rule.substring(markerIndex).trim()
    }

    private fun evaluateTemplateScript(script: String, node: RuleNode): String {
        JAVA_PUT_BASE_URL.findAll(script).forEach { match ->
            node.variables[match.groupValues[1]] = node.baseUrl
        }
        return STRING_LITERAL.findAll(script).lastOrNull()?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun evaluateBaseUrlMatch(expression: String, baseUrl: String): String {
        val match = BASE_URL_MATCH.find(expression) ?: return ""
        val pattern = match.groupValues[1]
        val groupIndex = match.groupValues[2].toIntOrNull() ?: 0
        return runCatching {
            Regex(pattern).find(baseUrl)?.groupValues?.getOrNull(groupIndex).orEmpty()
        }.getOrDefault("")
    }

    private fun evaluateJavaGet(expression: String, node: RuleNode): String {
        val key = JAVA_GET.find(expression)?.groupValues?.getOrNull(1).orEmpty()
        return node.variables[key].orEmpty()
    }

    private fun evaluateBookVariableDefault(expression: String, node: RuleNode): String {
        val match = BOOK_VARIABLE_DEFAULT.find(expression) ?: return ""
        val key = match.groupValues[1]
        val defaultValue = match.groupValues[2]
        return node.variables[key].orEmpty().ifBlank { defaultValue }
    }

    private fun evaluateElementRule(rule: String, element: Element): String {
        val cleanRule = normalizeRulePrefix(rule.trim())
        if (cleanRule.isBlank()) return ""
        if (isStrictJsonPath(cleanRule)) return ""
        if (cleanRule == "text") return element.text()
        if (cleanRule == "html") return element.html()
        if (cleanRule == "href") return element.absUrl("href").ifBlank { element.attr("href") }

        val tokens = cleanRule.split("@").filter { it.isNotBlank() }
        if (tokens.isEmpty()) return element.text()

        var current = listOf(element)
        tokens.forEachIndexed { index, token ->
            val extractor = ElementExtractor.fromToken(token)
            if (extractor != null) {
                return current.joinToString("\n") { extractor.extract(it) }.trim()
            }
            current = selectElements(current, token)
            if (current.isEmpty()) return ""
            if (index == tokens.lastIndex) {
                return current.joinToString("\n") { it.text() }.trim()
            }
        }
        return current.joinToString("\n") { it.text() }.trim()
    }

    private fun selectElements(parents: List<Element>, rawSelector: String): List<Element> {
        val selector = parseSelector(rawSelector)
        if (selector.css.isBlank()) return parents
        val selected = Elements()
        parents.forEach { parent ->
            if (selector.textQuery != null) {
                selected.addAll(parent.getAllElements().filter { element ->
                    element.text().contains(selector.textQuery)
                })
            } else {
                selected.addAll(parent.select(selector.css))
            }
        }
        var result = selected.toList()
        if (selector.includeIndexes.isNotEmpty()) {
            result = selector.includeIndexes.mapNotNull { index -> result.getBySignedIndex(index) }
        }
        if (selector.excludeIndexes.isNotEmpty()) {
            val excluded = selector.excludeIndexes.mapNotNull { result.getBySignedIndex(it) }.toSet()
            if (excluded.isNotEmpty()) result = result.filter { it !in excluded }
        }
        return result
    }

    private fun selectElementChain(parents: List<Element>, rawRule: String): List<Element> {
        var current = parents
        rawRule.split("@")
            .filter { it.isNotBlank() }
            .forEach { token ->
                if (ElementExtractor.fromToken(token) != null) return current
                current = selectElements(current, token)
                if (current.isEmpty()) return emptyList()
            }
        return current
    }

    private fun parseSelector(raw: String): ParsedSelector {
        return selectorCache.getOrCreate(raw) { rule ->
            workProbe?.onRuleCompiled("selector", rule)
            parseSelectorUncached(rule)
        }
    }

    private fun parseSelectorUncached(raw: String): ParsedSelector {
        var value = raw.trim()
        if (value.startsWith("+@css:")) value = value.removePrefix("+@css:")

        val excludeMatch = SELECTOR_EXCLUDE_PATTERN.matchEntire(value)
        if (excludeMatch != null) {
            return ParsedSelector(
                css = normalizeCss(excludeMatch.groupValues[1]),
                includeIndexes = emptyList(),
                excludeIndexes = excludeMatch.groupValues[2].split(":").map { it.toInt() },
                textQuery = textQuery(excludeMatch.groupValues[1])
            )
        }

        val includeMatch = SELECTOR_INCLUDE_PATTERN.matchEntire(value)
        if (includeMatch != null && !value.startsWith("[property")) {
            return ParsedSelector(
                css = normalizeCss(includeMatch.groupValues[1]),
                includeIndexes = includeMatch.groupValues[2].split(":").map { it.toInt() },
                excludeIndexes = emptyList(),
                textQuery = textQuery(includeMatch.groupValues[1])
            )
        }

        return ParsedSelector(
            css = normalizeCss(value),
            includeIndexes = emptyList(),
            excludeIndexes = emptyList(),
            textQuery = textQuery(value)
        )
    }

    private fun normalizeCss(raw: String): String {
        val value = raw.trim()
        return when {
            value.startsWith("class.") -> "." + value.removePrefix("class.")
            value.startsWith("id.") -> "#" + value.removePrefix("id.")
            value.startsWith("tag.") -> value.removePrefix("tag.")
            value.startsWith("text.") -> "*"
            value.startsWith("@css:") -> value.removePrefix("@css:").trim()
            else -> value
        }
    }

    private fun textQuery(raw: String): String? {
        return raw.trim().takeIf { it.startsWith("text.") }?.removePrefix("text.")
    }

    private fun applyFilters(base: String, filters: List<String>): String {
        if (filters.isEmpty()) return base.trim()
        var value = base
        var index = 0
        while (index < filters.size) {
            val pattern = filters[index]
            val replacement = filters.getOrNull(index + 1) ?: ""
            if (pattern.isNotBlank()) {
                value = runCatching {
                    filterRegex(pattern).replace(value, normalizeReplacement(replacement))
                }.getOrElse { value }
            }
            index += 2
        }
        return value.trim()
    }

    private fun filterRegex(pattern: String): Regex {
        return filterRegexCache.getOrCreate(pattern) { rule ->
            workProbe?.onRuleCompiled("filter", rule)
            Regex(rule)
        }
    }

    private fun normalizeReplacement(raw: String): String {
        if (raw.startsWith("$") && raw.getOrNull(1)?.isDigit() != true) {
            return raw.drop(1)
        }
        return raw
    }

    private fun cleanExecutableSuffix(rule: String?): String {
        if (rule.isNullOrBlank()) return ""
        val trimmed = rule.trimStart()
        if (trimmed.startsWith("@js:", ignoreCase = true)) {
            return executableTemplateLiteral(trimmed.substringAfter(":"))
        }
        return rule
            .lineSequence()
            .takeWhile { !it.trimStart().startsWith("@js:") }
            .joinToString("\n")
            .trim()
    }

    private fun normalizeRulePrefix(rule: String): String {
        val value = rule.trim()
        return when {
            value.startsWith("@JSon:", ignoreCase = true) -> value.substringAfter(":").trim()
            value.startsWith("@JSON:", ignoreCase = true) -> value.substringAfter(":").trim()
            else -> value
        }
    }

    private fun executableTemplateLiteral(script: String): String {
        return BACKTICK_LITERAL.find(script)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun isJsonPathLike(rule: String): Boolean {
        val value = normalizeRulePrefix(rule).substringBefore("##").trim()
        return value.startsWith("$") ||
            value.startsWith(".") ||
            value.startsWith("[") ||
            SIMPLE_JSON_FIELD.matches(value)
    }

    private fun isStrictJsonPath(rule: String): Boolean {
        val value = normalizeRulePrefix(rule).substringBefore("##").trim()
        return value.startsWith("$") || value.startsWith("[")
    }

    private fun normalizeJsonPath(rule: String): String {
        val value = normalizeRulePrefix(rule).substringBefore("##").trim()
        return when {
            value.startsWith("$") -> value
            value.startsWith(".") -> "$" + value
            value.startsWith("[") -> "$." + value
            SIMPLE_JSON_FIELD.matches(value) -> "$." + value
            else -> value
        }
    }

    private fun <T> List<T>.getBySignedIndex(index: Int): T? {
        val actual = if (index < 0) size + index else index
        return getOrNull(actual)
    }

    data class BodyContext(
        val json: JsonElement?,
        val document: Document?,
        val baseUrl: String,
        val variables: MutableMap<String, String> = mutableMapOf()
    )

    data class RuleNode(
        val json: JsonElement?,
        val element: Element?,
        val baseUrl: String,
        val variables: MutableMap<String, String> = mutableMapOf()
    )

    private data class ParsedSelector(
        val css: String,
        val includeIndexes: List<Int>,
        val excludeIndexes: List<Int>,
        val textQuery: String?
    )

    private enum class ElementExtractor {
        TEXT,
        HTML,
        TEXT_NODES,
        HREF,
        SRC,
        DATA_ORIGINAL,
        VALUE,
        CONTENT;

        fun extract(element: Element): String {
            return when (this) {
                TEXT -> element.text()
                HTML -> if (element.normalName() in OUTER_HTML_ELEMENTS) element.outerHtml() else element.html()
                TEXT_NODES -> element.textNodes().joinToString("\n") { it.text() }
                HREF -> element.attr("href")
                SRC -> element.attr("src")
                DATA_ORIGINAL -> element.attr("data-original")
                VALUE -> element.attr("value")
                CONTENT -> element.attr("content")
            }
        }

        companion object {
            fun fromToken(token: String): ElementExtractor? {
                return when (token.trim()) {
                    "text" -> TEXT
                    "html" -> HTML
                    "textNodes" -> TEXT_NODES
                    "href" -> HREF
                    "src" -> SRC
                    "data-original" -> DATA_ORIGINAL
                    "value" -> VALUE
                    "content" -> CONTENT
                    else -> null
                }
            }

            private val OUTER_HTML_ELEMENTS = setOf("img", "br", "hr", "input", "source")
        }
    }

    companion object {
        private const val RULE_CACHE_MAX_ENTRIES = 256
        private const val FILTER_SEPARATOR = "##"
        private const val STORED_VARIABLE_MARKER = "@get:{"
        private const val TEMPLATE_MARKER = "{{"
        private val TEMPLATE = Regex("""\{\{([\s\S]+?)\}\}""")
        private val STORED_VARIABLE = Regex("""@get:\{([^}]+)\}""")
        private val PUT_ENTRY = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*:\s*(?:"([^"]*)"|([^,}]+))""")
        private val JAVA_PUT_BASE_URL = Regex("""java\.put\("([^"]+)"\s*,\s*baseUrl\)""")
        private val STRING_LITERAL = Regex(""""([^"]*)"""")
        private val BACKTICK_LITERAL = Regex("""`([\s\S]*?)`""")
        private val SIMPLE_JSON_FIELD = Regex("""[A-Za-z0-9_\-]+""")
        private val BASE_URL_MATCH = Regex("""baseUrl\.match\(/(.+)/\)\[(\d+)]""")
        private val JAVA_GET = Regex("""java\.get(?:String)?\(["']([^"']+)["']\)""")
        private val BOOK_VARIABLE_DEFAULT =
            Regex("""String\(book\.getVariable\(['"]([^'"]+)['"]\)\)\s*\|\|\s*['"]([^'"]*)['"]""")
        private val SELECTOR_EXCLUDE_PATTERN = Regex("""^(.+)!(-?\d+(?::-?\d+)*)$""")
        private val SELECTOR_INCLUDE_PATTERN = Regex("""^(.+)\.(-?\d+(?::-?\d+)*)$""")
    }
}
