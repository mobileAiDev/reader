package com.ldp.reader.sourceengine.legado

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.util.Locale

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
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val parsedJson = runCatching { JsonParser.parseString(body) }.getOrNull()
            if (parsedJson != null) {
                return BodyContext(json = parsedJson, document = null, baseUrl = baseUrl)
            }
        }
        return BodyContext(json = null, document = Jsoup.parse(body, baseUrl), baseUrl = baseUrl)
    }

    fun list(rule: String?, context: BodyContext): List<RuleNode> {
        val stripped = stripHeaderPrefix(cleanListRuleSuffix(rule))
        if (stripped.isBlank()) return emptyList()

        // Strip trailing ##regex filters before splitting || / && / %% in list()
        val withoutFilter = splitFilterOutsideTemplates(stripped)?.first?.trim() ?: stripped.trim()
        if (withoutFilter.isBlank()) return emptyList()

        var cleanRule = withoutFilter
        var outerReverse = false
        if (cleanRule.startsWith("-") && !cleanRule.startsWith("->")) {
            outerReverse = true
            cleanRule = cleanRule.removePrefix("-").trimStart()
            if (cleanRule.isBlank()) return emptyList()
        }

        cleanRule = normalizeRulePrefix(cleanRule)
        if (cleanRule.isBlank()) return emptyList()

        val nodes = evaluateListExpression(cleanRule, context)
        return if (outerReverse && nodes.size > 1) nodes.asReversed() else nodes
    }

    private fun evaluateListExpression(rule: String, context: BodyContext): List<RuleNode> {
        val orCandidates = splitTopLevelOperator(rule, "||")
        if (orCandidates.size > 1) {
            for (candidate in orCandidates) {
                val trimmed = candidate.trim()
                if (trimmed.isNotEmpty()) {
                    val nodes = evaluateListBranch(trimmed, context)
                    if (nodes.isNotEmpty()) return nodes
                }
            }
            return emptyList()
        }
        return evaluateListBranch(rule.trim(), context)
    }

    private fun evaluateListBranch(branch: String, context: BodyContext): List<RuleNode> {
        val interleaveParts = splitTopLevelOperator(branch, "%%")
        if (interleaveParts.size > 1) {
            val lists = interleaveParts.map { evaluateListAtomic(it.trim(), context) }.filter { it.isNotEmpty() }
            return interleaveLists(lists)
        }
        val andParts = splitTopLevelOperator(branch, "&&")
        if (andParts.size > 1) {
            return andParts.flatMap { evaluateListAtomic(it.trim(), context) }
        }
        return evaluateListAtomic(branch, context)
    }

    private fun evaluateListAtomic(rawRule: String, context: BodyContext): List<RuleNode> {
        if (rawRule.isBlank()) return emptyList()
        var cleanRule = rawRule
        var reverse = false
        if (cleanRule.startsWith("-") && !cleanRule.startsWith("->")) {
            reverse = true
            cleanRule = cleanRule.removePrefix("-").trimStart()
        }
        cleanRule = normalizeRulePrefix(cleanRule)
        if (cleanRule.isBlank()) return emptyList()

        // AllInOne leading ':' regex list extraction
        if (cleanRule.startsWith(":") && cleanRule.length > 1) {
            val nodes = evaluateAllInOneRegexList(cleanRule.substring(1), context)
            return if (reverse && nodes.size > 1) nodes.asReversed() else nodes
        }

        val nodes = when {
            context.json != null && isJsonPathLike(cleanRule) -> {
                selectJsonChain(listOf(context.json), cleanRule)
                    .flatMap { selected ->
                        if (selected.isJsonArray) selected.asJsonArray.toList() else listOf(selected)
                    }
                    .map {
                        RuleNode(
                            json = it,
                            element = null,
                            baseUrl = context.baseUrl,
                            variables = LinkedHashMap(context.variables)
                        )
                    }
            }
            context.json == null && isStrictJsonPath(cleanRule) -> emptyList()
            else -> {
                val document = context.document ?: return emptyList()
                selectElementChain(listOf(document), cleanRule)
                    .map {
                        RuleNode(
                            json = null,
                            element = it,
                            baseUrl = context.baseUrl,
                            variables = LinkedHashMap(context.variables)
                        )
                    }
            }
        }
        return if (reverse && nodes.size > 1) nodes.asReversed() else nodes
    }

    fun string(rule: String?, node: RuleNode): String {
        if (rule.isNullOrBlank()) return ""
        val headerStripped = stripHeaderPrefix(rule)
        if (headerStripped.isBlank()) return ""

        if (node.variables.containsKey(REGEX_GROUP_COUNT_KEY)) {
            return evaluateRegexGroupNodeRule(headerStripped, node)
        }

        if (!containsExecutableJs(headerStripped)) {
            return evaluateNonJsString(headerStripped, node)
        }

        val pipeline = splitExecutablePipeline(headerStripped)
        var current = if (pipeline.preJsRule.isNotBlank()) {
            evaluateNonJsString(pipeline.preJsRule, node)
        } else {
            val fallbackLiteral = extractStandaloneJsTemplateOrLiteral(pipeline.jsScripts.firstOrNull().orEmpty())
            if (fallbackLiteral != null) {
                if (fallbackLiteral.contains(TEMPLATE_MARKER) || fallbackLiteral.contains(STORED_VARIABLE_MARKER)) {
                    evaluateNonJsString(fallbackLiteral, node)
                } else {
                    fallbackLiteral
                }
            } else {
                ""
            }
        }

        if (pipeline.jsScripts.isNotEmpty()) {
            val startIndex = if (pipeline.preJsRule.isBlank() && current.isNotEmpty()) 1 else 0
            for (idx in startIndex until pipeline.jsScripts.size) {
                current = applyLightweightJsTransform(
                    script = pipeline.jsScripts[idx],
                    current = current,
                    hadPreRule = pipeline.preJsRule.isNotBlank() || idx > 0
                )
            }
        }

        if (pipeline.postJsFilter != null && current.isNotEmpty()) {
            val filterParts = splitFilterOutsideTemplates("##${pipeline.postJsFilter}")
            if (filterParts != null) {
                workProbe?.onRuleCompiled("filter-split", "##${pipeline.postJsFilter}")
                current = applyFilters(current, filterParts.second)
            }
        }
        return current.trim()
    }

    fun resolveUrl(baseUrl: String, url: String): String {
        return urlBuilder.resolveUrl(baseUrl, url)
    }

    private fun evaluateNonJsString(rawRule: String, node: RuleNode): String {
        val trimmedRule = rawRule.trim()
        if (trimmedRule.isEmpty()) return ""

        val variableRendered = renderStoredVariables(trimmedRule, node)
        val (valueRule, putRule) = splitPutSuffix(variableRendered)
        if (valueRule.startsWith("@put:")) {
            applyPutRule(valueRule, node)
            return ""
        }
        if (valueRule.startsWith("@get:")) {
            return readStoredVariable(valueRule, node)
        }

        val filterSplit = splitFilterOutsideTemplates(valueRule)
        if (filterSplit != null) {
            workProbe?.onRuleCompiled("filter-split", valueRule)
        }
        val baseExpr = filterSplit?.first ?: valueRule
        val filters = filterSplit?.second

        // Leading ##regex##replacement (or ##regex##replacement###) against raw node HTML / JSON
        if (baseExpr.isBlank() && filters != null) {
            val rawSource = rawNodeSourceForLeadingRegex(node)
            putRule?.let { applyPutRule(it, node) }
            if (rawSource.isEmpty()) return ""
            return applyFilters(rawSource, filters)
        }

        val normalizedBase = normalizeRulePrefix(baseExpr)
        val explicitJsonMode = isExplicitJsonPrefix(baseExpr)
        val explicitXPathMode = isExplicitXPathPrefix(baseExpr)

        val candidates = splitTopLevelOperator(normalizedBase, "||")
        for (candidate in candidates) {
            val branchExpr = reapplyInheritedMode(candidate.trim(), explicitJsonMode, explicitXPathMode)
            if (branchExpr.isEmpty()) continue
            val items = evaluateBranchItems(branchExpr, node, explicitJsonMode)
            if (items.isEmpty()) continue
            val formatted = formatItemsWithFilters(items, filters)
            if (formatted.isNotBlank()) {
                putRule?.let { applyPutRule(it, node) }
                return formatted
            }
        }

        putRule?.let { applyPutRule(it, node) }
        return ""
    }

    private fun reapplyInheritedMode(
        branch: String,
        explicitJsonMode: Boolean,
        explicitXPathMode: Boolean
    ): String {
        if (branch.isEmpty()) return ""
        if (explicitXPathMode && !XPathLite.isXPathToken(branch) && !branch.startsWith("@xpath:", ignoreCase = true)) {
            return "./$branch"
        }
        if (explicitJsonMode &&
            !branch.startsWith("$") &&
            !branch.startsWith(".") &&
            !branch.startsWith("[") &&
            !branch.contains("{$") &&
            !branch.contains("{{") &&
            !branch.startsWith("@json:", ignoreCase = true)
        ) {
            return "$.$branch"
        }
        return normalizeRulePrefix(branch)
    }

    private fun evaluateBranchItems(
        branch: String,
        node: RuleNode,
        explicitJsonMode: Boolean
    ): List<String> {
        val interleaveParts = splitTopLevelOperator(branch, "%%")
        if (interleaveParts.size > 1) {
            val lists = interleaveParts
                .map { evaluateAtomicItems(reapplyInheritedMode(it.trim(), explicitJsonMode, false), node) }
                .filter { it.isNotEmpty() }
            return interleaveLists(lists)
        }
        val andParts = splitTopLevelOperator(branch, "&&")
        if (andParts.size > 1) {
            return andParts.flatMap {
                evaluateAtomicItems(reapplyInheritedMode(it.trim(), explicitJsonMode, false), node)
            }
        }
        return evaluateAtomicItems(branch, node)
    }

    private fun evaluateAtomicItems(rawExpr: String, node: RuleNode): List<String> {
        val expr = normalizeRulePrefix(rawExpr.trim())
        if (expr.isBlank()) return emptyList()
        if (expr.startsWith("@put:")) {
            applyPutRule(expr, node)
            return emptyList()
        }
        if (expr.startsWith("@get:")) {
            val v = readStoredVariable(expr, node)
            return if (v.isEmpty()) emptyList() else listOf(v)
        }

        if (expr.contains(TEMPLATE_MARKER)) {
            var rendered = renderTemplate(expr, node)
            if (node.json != null && rendered.contains("{$") && SINGLE_BRACE_JSON_TEMPLATE.containsMatchIn(rendered)) {
                rendered = SINGLE_BRACE_JSON_TEMPLATE.replace(rendered) { m ->
                    evaluateNonJsString(m.groupValues[1].trim(), node)
                }
            }
            return if (rendered.isEmpty()) emptyList() else listOf(rendered)
        }

        if (node.json != null && expr.contains("{$") && SINGLE_BRACE_JSON_TEMPLATE.containsMatchIn(expr)) {
            val rendered = SINGLE_BRACE_JSON_TEMPLATE.replace(expr) { m ->
                evaluateNonJsString(m.groupValues[1].trim(), node)
            }
            return if (rendered.isEmpty()) emptyList() else listOf(rendered)
        }

        // AllInOne ':regex' capture extraction in string()
        if (expr.startsWith(":") && expr.length > 1 && !expr.startsWith("::")) {
            val rawSource = rawNodeSourceForLeadingRegex(node)
            if (rawSource.isEmpty()) return emptyList()
            val extracted = runCatching {
                val match = filterRegex(expr.substring(1)).find(rawSource)
                when {
                    match == null -> ""
                    match.groupValues.size > 1 -> match.groupValues[1]
                    else -> match.value
                }
            }.getOrDefault("")
            return if (extracted.isEmpty()) emptyList() else listOf(extracted)
        }

        return when {
            node.json != null && (expr.startsWith("$") || isJsonPathLike(expr)) -> {
                evaluateJsonRuleItems(expr, node.json)
            }
            node.element != null -> evaluateElementRuleItems(expr, node.element)
            else -> emptyList()
        }
    }

    private fun formatItemsWithFilters(items: List<String>, filters: List<String>?): String {
        if (items.isEmpty()) return ""
        if (filters == null || filters.isEmpty()) {
            return if (items.size == 1) {
                items[0].trim()
            } else {
                items.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            }
        }
        return if (items.size > 1 && !filtersContainExplicitNewline(filters)) {
            items.map { applyFilters(it, filters) }
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .trim()
        } else {
            val joined = if (items.size == 1) items[0] else items.filter { it.isNotBlank() }.joinToString("\n")
            applyFilters(joined, filters)
        }
    }

    private fun filtersContainExplicitNewline(filters: List<String>): Boolean {
        for (i in filters.indices step 2) {
            val pat = filters[i]
            if ('\n' in pat || pat.contains("\\n")) return true
        }
        return false
    }

    private fun rawNodeSourceForLeadingRegex(node: RuleNode): String {
        node.element?.let { el ->
            return if (el is Document) el.html() else el.outerHtml()
        }
        node.json?.let { j ->
            return if (j.isJsonNull) "" else if (j.isJsonPrimitive) j.asJsonPrimitive.asString else j.toString()
        }
        return ""
    }

    private fun evaluateAllInOneRegexList(pattern: String, context: BodyContext): List<RuleNode> {
        val rawBody = when {
            context.document != null -> context.document.html()
            context.json != null -> context.json.toString()
            else -> ""
        }
        if (rawBody.isEmpty()) return emptyList()
        return runCatching {
            filterRegex(pattern).findAll(rawBody).map { match ->
                val vars = LinkedHashMap<String, String>(context.variables)
                vars[REGEX_GROUP_COUNT_KEY] = match.groupValues.size.toString()
                match.groupValues.forEachIndexed { idx, value ->
                    vars["$REGEX_GROUP_PREFIX$idx"] = value
                }
                RuleNode(
                    json = null,
                    element = context.document,
                    baseUrl = context.baseUrl,
                    variables = vars
                )
            }.toList()
        }.getOrDefault(emptyList())
    }

    private fun evaluateRegexGroupNodeRule(rawRule: String, node: RuleNode): String {
        val filterSplit = splitFilterOutsideTemplates(rawRule.trim())
        if (filterSplit != null) {
            workProbe?.onRuleCompiled("filter-split", rawRule.trim())
        }
        val base = filterSplit?.first ?: rawRule.trim()
        val filters = filterSplit?.second
        val rendered = REGEX_CAPTURE_REF.replace(base) { m ->
            val idx = m.groupValues[1]
            node.variables["$REGEX_GROUP_PREFIX$idx"].orEmpty()
        }
        return if (filters != null) applyFilters(rendered, filters) else rendered.trim()
    }

    private fun renderTemplate(rule: String, node: RuleNode): String {
        if (!rule.contains(TEMPLATE_MARKER)) return rule
        workProbe?.onRuleCompiled("template-scan", rule)
        return TEMPLATE.replace(rule) { match ->
            val inner = match.groupValues[1].trim()
            when {
                inner.startsWith("@@") -> string(inner.removePrefix("@@"), node)
                inner.startsWith("@css:", ignoreCase = true) ||
                    inner.startsWith("@xpath:", ignoreCase = true) ||
                    inner.startsWith("@json:", ignoreCase = true) -> string(inner, node)
                inner.startsWith("$") && node.json != null -> evaluateNonJsString(inner, node)
                inner == "baseUrl" -> node.baseUrl
                inner == "book.name" -> node.variables["bookName"].orEmpty()
                inner == "result" -> ""
                inner.startsWith("baseUrl.match") -> evaluateBaseUrlMatch(inner, node.baseUrl)
                inner.startsWith("java.get") -> evaluateJavaGet(inner, node)
                inner.startsWith("String(book.getVariable") -> evaluateBookVariableDefault(inner, node)
                inner.contains("java.put") -> evaluateTemplateScript(inner, node)
                else -> evaluateSimpleJsStringConcat(inner) ?: ""
            }
        }
    }

    private fun evaluateSimpleJsStringConcat(expr: String): String? {
        if (!expr.startsWith("'") && !expr.startsWith("\"")) return null
        val out = StringBuilder()
        var i = 0
        while (i < expr.length) {
            while (i < expr.length && expr[i].isWhitespace()) i++
            if (i >= expr.length) break
            val quote = expr[i]
            if (quote != '\'' && quote != '"') return null
            i++
            while (i < expr.length && expr[i] != quote) {
                if (expr[i] == '\\' && i + 1 < expr.length) {
                    i++
                    when (expr[i]) {
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        '\\' -> out.append('\\')
                        '\'' -> out.append('\'')
                        '"' -> out.append('"')
                        else -> out.append(expr[i])
                    }
                } else {
                    out.append(expr[i])
                }
                i++
            }
            if (i >= expr.length || expr[i] != quote) return null
            i++
            while (i < expr.length && expr[i].isWhitespace()) i++
            if (i < expr.length) {
                if (expr[i] != '+') return null
                i++
            }
        }
        return out.toString()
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
            val valueRule = match.groupValues[2]
                .ifBlank { match.groupValues[3] }
                .ifBlank { match.groupValues[4].trim() }
            node.variables[key] = evaluateNonJsString(valueRule, node)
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

    // --- JSONPath Chain, Root Array, Slice & Hybrid HTML Evaluation ---

    private fun selectJsonChain(initial: List<JsonElement>, rawRule: String): List<JsonElement> {
        val steps = splitJsonChainSteps(rawRule)
        var current = initial
        for (step in steps) {
            if (current.isEmpty()) return emptyList()
            current = current.flatMap { el -> selectSingleJsonStep(el, step) }
        }
        return current
    }

    private fun evaluateJsonRuleItems(rawRule: String, root: JsonElement): List<String> {
        val steps = splitJsonChainSteps(rawRule)
        if (steps.isEmpty()) return emptyList()
        var current = listOf(root)
        for (idx in steps.indices) {
            val step = steps[idx]
            if (idx > 0 && !isJsonPathStep(step)) {
                // Hybrid JSON string containing HTML -> JSoup/XPath extraction
                val remainingHtmlRule = steps.subList(idx, steps.size).joinToString("@")
                return current.flatMap { jsonEl ->
                    val html = jsonEl.asPlainString()
                    if (html.isBlank()) {
                        emptyList()
                    } else {
                        evaluateElementRuleItems(remainingHtmlRule, Jsoup.parseBodyFragment(html))
                    }
                }
            }
            current = current.flatMap { el -> selectSingleJsonStep(el, step) }
            if (current.isEmpty()) return emptyList()
        }
        return current.flatMap { el ->
            if (el.isJsonArray) {
                el.asJsonArray.mapNotNull { item -> item.asPlainString().takeIf { it.isNotEmpty() } }
            } else {
                val str = el.asPlainString()
                if (str.isEmpty()) emptyList() else listOf(str)
            }
        }
    }

    private fun isJsonPathStep(step: String): Boolean {
        val trimmed = normalizeRulePrefix(step.trim())
        return trimmed.startsWith("$") ||
            trimmed.startsWith(".[") ||
            trimmed.startsWith("[") ||
            SIMPLE_JSON_FIELD.matches(trimmed)
    }

    private fun splitJsonChainSteps(rawRule: String): List<String> {
        if ('@' !in rawRule) return listOf(rawRule.trim())
        val steps = ArrayList<String>()
        var bracketDepth = 0
        var parenDepth = 0
        var quote = '\u0000'
        var start = 0
        var i = 0
        while (i < rawRule.length) {
            val ch = rawRule[i]
            when {
                quote != '\u0000' -> {
                    if (ch == '\\' && i + 1 < rawRule.length) {
                        i += 2
                        continue
                    }
                    if (ch == quote) quote = '\u0000'
                }
                ch == '"' || ch == '\'' -> quote = ch
                ch == '[' -> bracketDepth++
                ch == ']' && bracketDepth > 0 -> bracketDepth--
                ch == '(' -> parenDepth++
                ch == ')' && parenDepth > 0 -> parenDepth--
                ch == '@' && bracketDepth == 0 && parenDepth == 0 -> {
                    val isModePrefix = i == start && (
                        rawRule.startsWith("@json:", i, ignoreCase = true) ||
                            rawRule.startsWith("@css:", i, ignoreCase = true) ||
                            rawRule.startsWith("@xpath:", i, ignoreCase = true)
                        )
                    if (!isModePrefix) {
                        val seg = rawRule.substring(start, i).trim()
                        if (seg.isNotEmpty()) steps.add(seg)
                        start = i + 1
                    }
                }
            }
            i++
        }
        val tail = rawRule.substring(start).trim()
        if (tail.isNotEmpty()) steps.add(tail)
        return steps
    }

    private fun selectSingleJsonStep(root: JsonElement, rawStep: String): List<JsonElement> {
        val normalized = normalizeJsonPath(rawStep)
        if (normalized == "$") return listOf(root)

        // Handle array slice [start:end] at the end or middle of path, and root array indexing $.[0] / $[0]
        if (!JSON_SLICE_DETECTOR.containsMatchIn(normalized) &&
            !normalized.startsWith("$.[") &&
            !normalized.contains("['") &&
            !normalized.contains("[\"")
        ) {
            return jsonPath.select(root, normalized)
        }

        // Convert bracket-quoted keys $.a['b'] / $.a["b"] -> $.a.b when safe
        val unquotedPath = BRACKET_QUOTED_KEY_REGEX.replace(normalized) { m ->
            ".${m.groupValues[1]}"
        }.replace("$..", "$..").let { p ->
            if (p.startsWith("$..")) p else p.replace("$.", "$.").replace("..", ".")
        }

        // Check if path starts with root array bracket $.[idx] / $.[*] / $.[:10]
        var current = listOf(root)
        var rest = if (normalized.startsWith("$.")) unquotedPath.removePrefix("$.") else unquotedPath.removePrefix("$")
        if (rest.startsWith("[")) {
            val closeIdx = rest.indexOf(']')
            if (closeIdx > 0) {
                val bracketInner = rest.substring(1, closeIdx).trim()
                if (!bracketInner.startsWith("?")) {
                    current = current.flatMap { applyJsonArrayBracket(it, bracketInner) }
                    rest = rest.substring(closeIdx + 1).removePrefix(".")
                    if (rest.isEmpty()) return current
                }
            }
        }

        val sliceMatch = TRAILING_JSON_SLICE_REGEX.matchEntire(rest)
        if (sliceMatch != null) {
            val prefixField = sliceMatch.groupValues[1]
            val sliceSpec = sliceMatch.groupValues[2]
            val selected = if (prefixField.isEmpty()) {
                current
            } else {
                current.flatMap { jsonPath.select(it, "$.$prefixField") }
            }
            return selected.flatMap { applyJsonArrayBracket(it, sliceSpec) }
        }

        return current.flatMap { jsonPath.select(it, "$.$rest") }
    }

    private fun applyJsonArrayBracket(element: JsonElement, bracketSpec: String): List<JsonElement> {
        if (!element.isJsonArray) {
            return if (bracketSpec == "*") listOf(element) else emptyList()
        }
        val arr = element.asJsonArray
        val size = arr.size()
        if (size == 0) return emptyList()
        if (bracketSpec == "*") return arr.toList()
        bracketSpec.toIntOrNull()?.let { idx ->
            val actual = if (idx < 0) size + idx else idx
            return if (actual in 0 until size) listOf(arr.get(actual)) else emptyList()
        }
        if (':' in bracketSpec) {
            val parts = bracketSpec.split(':')
            val startRaw = parts[0].trim()
            val endRaw = parts.getOrNull(1)?.trim().orEmpty()
            val start = if (startRaw.isEmpty()) 0 else {
                val s = startRaw.toIntOrNull() ?: return emptyList()
                if (s < 0) (size + s).coerceAtLeast(0) else s
            }
            // JSONPath slice [start:end] is end-exclusive in Jayway JsonPath (Legado's JSON backend)
            val endExclusive = if (endRaw.isEmpty()) size else {
                val e = endRaw.toIntOrNull() ?: return emptyList()
                if (e < 0) (size + e).coerceAtLeast(0) else e.coerceAtMost(size)
            }
            if (start >= size || start >= endExclusive) return emptyList()
            val out = ArrayList<JsonElement>(endExclusive - start)
            for (i in start until endExclusive) {
                out.add(arr.get(i))
            }
            return out
        }
        return emptyList()
    }

    private fun JsonElement.asPlainString(): String {
        if (isJsonNull) return ""
        if (isJsonPrimitive) return asJsonPrimitive.asString
        return toString()
    }

    // --- HTML / CSS / JSoup / XPath Element Evaluation ---

    private fun evaluateElementRuleItems(rule: String, element: Element): List<String> {
        val cleanRule = normalizeRulePrefix(rule.trim())
        if (cleanRule.isBlank()) return emptyList()
        if (isStrictJsonPath(cleanRule)) return emptyList()
        if (cleanRule == "text") return listOf(element.text())
        if (cleanRule == "html") return listOf(ElementExtractor.HTML.extract(element))
        if (cleanRule == "ownText") return listOf(element.ownText())
        if (cleanRule == "all") return listOf(element.outerHtml())
        if (cleanRule == "href") {
            return listOf(element.absUrl("href").ifBlank { element.attr("href") })
        }

        val tokens = splitChainTokens(cleanRule)
        if (tokens.isEmpty()) return listOf(element.text())

        var current = listOf(element)
        tokens.forEachIndexed { index, token ->
            val isLast = index == tokens.lastIndex
            if (isLast) {
                val extractor = ElementExtractor.fromTerminalToken(token, current)
                if (extractor != null) {
                    return current.map { extractor.extract(it) }
                }
                if (XPathLite.isXPathToken(token) && XPathLite.hasTerminalExtraction(token)) {
                    val out = XPathLite.evaluateStringList(current, token)
                    return out
                }
            } else {
                // Keep exact historical short-circuit if a known strict extractor appeared mid-chain
                val strictExtractor = ElementExtractor.fromToken(token)
                if (strictExtractor != null) {
                    return current.map { strictExtractor.extract(it) }
                }
            }

            current = selectElements(current, token)
            if (current.isEmpty()) return emptyList()
            if (isLast) {
                return current.map { it.text() }
            }
        }
        return current.map { it.text() }
    }

    private fun selectElements(parents: List<Element>, rawSelector: String): List<Element> {
        if (XPathLite.isXPathToken(rawSelector)) {
            return XPathLite.selectElements(parents, rawSelector)
        }
        val selector = parseSelector(rawSelector)
        if (selector.css.isBlank() && !selector.isChildren && selector.textQuery == null) return parents
        val selected = LinkedHashSet<Element>()
        parents.forEach { parent ->
            when {
                selector.isChildren -> selected.addAll(parent.children())
                selector.textQuery != null -> selected.addAll(selectByTextQuery(parent, selector.textQuery))
                else -> {
                    val matched = runCatching { parent.select(selector.css) }.getOrElse { Elements() }
                    selected.addAll(matched)
                }
            }
        }
        var result = selected.toList()
        if (selector.bracketSpec != null) {
            result = applyBracketIndexSpec(result, selector.bracketSpec)
        }
        if (selector.includeIndexes.isNotEmpty()) {
            result = selector.includeIndexes.mapNotNull { index -> result.getBySignedIndex(index) }
        }
        if (selector.excludeIndexes.isNotEmpty()) {
            val excluded = selector.excludeIndexes.mapNotNull { result.getBySignedIndex(it) }.toSet()
            if (excluded.isNotEmpty()) result = result.filter { it !in excluded }
        }
        return result
    }

    private fun applyBracketIndexSpec(items: List<Element>, spec: BracketIndexSpec): List<Element> {
        if (items.isEmpty()) return emptyList()
        val resolvedIndices = ArrayList<Int>()
        for (segment in spec.segments) {
            when (segment) {
                is IndexSegment.Single -> {
                    val actual = if (segment.index < 0) items.size + segment.index else segment.index
                    if (actual in items.indices) resolvedIndices.add(actual)
                }
                is IndexSegment.Slice -> {
                    resolvedIndices.addAll(segment.resolve(items.size))
                }
            }
        }
        return if (spec.exclude) {
            val excludedSet = resolvedIndices.toHashSet()
            items.filterIndexed { idx, _ -> idx !in excludedSet }
        } else {
            resolvedIndices.map { items[it] }
        }
    }

    private fun selectByTextQuery(parent: Element, query: String): List<Element> {
        if (query.isEmpty()) return emptyList()
        val candidates = parent.getAllElements().filter { element ->
            element !is Document && (parent !is Document || element !== parent)
        }
        val ownMatches = candidates.filter { element -> element.ownText().contains(query) }
        if (ownMatches.isNotEmpty()) {
            val innermostOwn = ownMatches.filter { element ->
                element.children().none { child -> child.text().contains(query) }
            }
            return innermostOwn.ifEmpty { ownMatches }
        }
        return candidates.filter { element ->
            element.text().contains(query) &&
                element.children().none { child -> child.text().contains(query) }
        }
    }

    private fun selectElementChain(parents: List<Element>, rawRule: String): List<Element> {
        var current = parents
        splitChainTokens(rawRule)
            .forEach { token ->
                if (ElementExtractor.fromToken(token) != null) return current
                current = selectElements(current, token)
                if (current.isEmpty()) return emptyList()
            }
        return current
    }

    private fun splitChainTokens(rawRule: String): List<String> {
        if ('[' !in rawRule &&
            !rawRule.contains("//") &&
            !rawRule.contains("./") &&
            !rawRule.contains("@css:", ignoreCase = true) &&
            !rawRule.contains("@xpath:", ignoreCase = true)
        ) {
            return rawRule.split("@").filter { it.isNotBlank() }
        }
        val tokens = ArrayList<String>()
        var bracketDepth = 0
        var parenDepth = 0
        var quoteChar = '\u0000'
        var tokenStart = 0
        var index = 0
        while (index < rawRule.length) {
            val ch = rawRule[index]
            when {
                quoteChar != '\u0000' -> {
                    if (ch == '\\' && index + 1 < rawRule.length) {
                        index += 2
                        continue
                    }
                    if (ch == quoteChar) quoteChar = '\u0000'
                }
                ch == '"' || ch == '\'' -> quoteChar = ch
                ch == '[' -> bracketDepth++
                ch == ']' && bracketDepth > 0 -> bracketDepth--
                ch == '(' -> parenDepth++
                ch == ')' && parenDepth > 0 -> parenDepth--
                ch == '@' && bracketDepth == 0 && parenDepth == 0 -> {
                    val prev = if (index > tokenStart) rawRule[index - 1] else '\u0000'
                    val isXPathAttrAxis = prev == '/'
                    val isTokenStartPrefix = index == tokenStart &&
                        (rawRule.startsWith("@css:", index, ignoreCase = true) ||
                            rawRule.startsWith("@xpath:", index, ignoreCase = true))
                    val isPlusCssPrefix = index == tokenStart + 1 &&
                        prev == '+' &&
                        rawRule.startsWith("@css:", index, ignoreCase = true)
                    if (!isXPathAttrAxis && !isTokenStartPrefix && !isPlusCssPrefix) {
                        val segment = rawRule.substring(tokenStart, index).trim()
                        if (segment.isNotEmpty()) tokens.add(segment)
                        tokenStart = index + 1
                    }
                }
            }
            index++
        }
        val tail = rawRule.substring(tokenStart).trim()
        if (tail.isNotEmpty()) tokens.add(tail)
        return tokens
    }

    private fun parseSelector(raw: String): ParsedSelector {
        return selectorCache.getOrCreate(raw) { rule ->
            workProbe?.onRuleCompiled("selector", rule)
            parseSelectorUncached(rule)
        }
    }

    private fun parseSelectorUncached(raw: String): ParsedSelector {
        var value = raw.trim()
        if (value.startsWith("+@css:", ignoreCase = true)) {
            value = value.substring(6).trim()
        } else if (value.startsWith("@css:", ignoreCase = true)) {
            value = value.substring(5).trim()
        }

        // 1. Check trailing Legado bracket index/slice/exclusion suffix: e.g. [0], [-1], [1:3], [1:], [!0,1], .[-1,-2]
        var bracketSpec: BracketIndexSpec? = null
        val bracketMatch = SELECTOR_BRACKET_INDEX_PATTERN.matchEntire(value)
        if (bracketMatch != null) {
            val parsedBracket = parseBracketIndexSpec(
                leadingBang = bracketMatch.groupValues[2] == "!",
                inner = bracketMatch.groupValues[3]
            )
            if (parsedBracket != null) {
                value = bracketMatch.groupValues[1].trim()
                bracketSpec = parsedBracket
            }
        }

        // 2. Check !0:1:2 or !0,1,2 exclusion suffix
        val excludeMatch = SELECTOR_EXCLUDE_PATTERN.matchEntire(value)
        if (excludeMatch != null) {
            val base = excludeMatch.groupValues[1]
            return ParsedSelector(
                css = normalizeCss(base),
                includeIndexes = emptyList(),
                excludeIndexes = splitIndexNumbers(excludeMatch.groupValues[2]),
                textQuery = textQuery(base),
                isChildren = isChildrenToken(base),
                bracketSpec = bracketSpec
            )
        }

        // 3. Check .0 or .-1 or .3:4:5 inclusion suffix
        val includeMatch = SELECTOR_INCLUDE_PATTERN.matchEntire(value)
        if (includeMatch != null && !value.startsWith("[property")) {
            val base = includeMatch.groupValues[1]
            return ParsedSelector(
                css = normalizeCss(base),
                includeIndexes = splitIndexNumbers(includeMatch.groupValues[2]),
                excludeIndexes = emptyList(),
                textQuery = textQuery(base),
                isChildren = isChildrenToken(base),
                bracketSpec = bracketSpec
            )
        }

        return ParsedSelector(
            css = normalizeCss(value),
            includeIndexes = emptyList(),
            excludeIndexes = emptyList(),
            textQuery = textQuery(value),
            isChildren = isChildrenToken(value),
            bracketSpec = bracketSpec
        )
    }

    private fun splitIndexNumbers(rawNumbers: String): List<Int> {
        return rawNumbers.split(':', ',').mapNotNull { it.trim().toIntOrNull() }
    }

    private fun parseBracketIndexSpec(leadingBang: Boolean, inner: String): BracketIndexSpec? {
        val trimmed = inner.trim()
        if (trimmed.isEmpty()) return null
        val exclude = leadingBang || trimmed.startsWith("!")
        val body = trimmed.removePrefix("!").trim()
        if (body.isEmpty()) return null
        val segments = ArrayList<IndexSegment>()
        for (part in body.split(',')) {
            val item = part.trim()
            if (item.isEmpty()) continue
            if (':' in item) {
                val sliceParts = item.split(':')
                if (sliceParts.size > 3) return null
                val startVal = sliceParts[0].trim().let { if (it.isEmpty()) null else it.toIntOrNull() ?: return null }
                val endVal = sliceParts[1].trim().let { if (it.isEmpty()) null else it.toIntOrNull() ?: return null }
                val stepVal = sliceParts.getOrNull(2)?.trim()?.let {
                    if (it.isEmpty()) null else it.toIntOrNull()?.takeIf { s -> s != 0 } ?: return null
                }
                segments.add(IndexSegment.Slice(startVal, endVal, stepVal))
            } else {
                val idx = item.toIntOrNull() ?: return null
                segments.add(IndexSegment.Single(idx))
            }
        }
        return if (segments.isEmpty()) null else BracketIndexSpec(exclude = exclude, segments = segments)
    }

    private fun isChildrenToken(raw: String): Boolean {
        return raw.trim().equals("children", ignoreCase = false)
    }

    private fun normalizeCss(raw: String): String {
        val value = raw.trim()
        return when {
            value == "children" -> ""
            value.startsWith("class.") -> {
                val cls = value.removePrefix("class.").trim()
                if (' ' in cls) {
                    cls.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }.joinToString("") { ".$it" }
                } else {
                    ".$cls"
                }
            }
            value.startsWith("id.") -> "#" + value.removePrefix("id.").trim()
            value.startsWith("tag.") -> value.removePrefix("tag.").trim()
            value.startsWith("text.") -> "*"
            value.startsWith("@css:", ignoreCase = true) -> value.substring(5).trim()
            value.startsWith("+@css:", ignoreCase = true) -> value.substring(6).trim()
            else -> value
        }
    }

    private fun textQuery(raw: String): String? {
        return raw.trim().takeIf { it.startsWith("text.") }?.removePrefix("text.")
    }

    // --- Regex Filter Parsing & Execution (##pattern##replacement and ### extractFirst) ---

    private fun splitFilterOutsideTemplates(rule: String): Pair<String, List<String>>? {
        if (!rule.contains(FILTER_SEPARATOR)) return null
        val parts = ArrayList<String>()
        var templateDepth = 0
        var start = 0
        var i = 0
        while (i < rule.length) {
            when {
                rule.startsWith("{{", i) -> {
                    templateDepth++
                    i += 2
                }
                rule.startsWith("}}", i) && templateDepth > 0 -> {
                    templateDepth--
                    i += 2
                }
                templateDepth == 0 && rule.startsWith(FILTER_SEPARATOR, i) -> {
                    parts.add(rule.substring(start, i))
                    i += 2
                    start = i
                }
                else -> i++
            }
        }
        if (parts.isEmpty()) return null
        parts.add(rule.substring(start))
        return parts.first() to parts.drop(1)
    }

    private fun applyFilters(base: String, filters: List<String>): String {
        if (filters.isEmpty()) return base.trim()

        // Legado `rule##pattern##replacement###` (or `####`): extract & format ONLY the first regex match
        if (filters.size == 3 && (filters[2].isEmpty() || filters[2].trimStart().startsWith("#"))) {
            val pattern = filters[0]
            val replacement = filters[1]
            if (pattern.isBlank()) return base.trim()
            return runCatching {
                val regex = filterRegex(pattern)
                val match = regex.find(base) ?: return@runCatching ""
                regex.replaceFirst(match.value, normalizeReplacement(replacement)).trim()
            }.getOrElse { base.trim() }
        }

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
        val dropped = if (raw.startsWith("$") && raw.getOrNull(1)?.isDigit() != true) {
            raw.drop(1)
        } else {
            raw
        }
        if ('\\' !in dropped && '$' !in dropped) return dropped
        val out = StringBuilder(dropped.length)
        var i = 0
        while (i < dropped.length) {
            val ch = dropped[i]
            if (ch == '\\' && i + 1 < dropped.length) {
                when (val next = dropped[i + 1]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '\\', '$' -> out.append('\\').append(next)
                    else -> out.append('\\').append(next)
                }
                i += 2
                continue
            }
            if (ch == '$' && dropped.getOrNull(i + 1)?.isDigit() != true) {
                out.append("\\$")
                i++
                continue
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    // --- Combinator Operators (||, &&, %%) & Executable JS Pipeline ---

    private fun splitTopLevelOperator(rule: String, op: String): List<String> {
        if (!rule.contains(op)) return listOf(rule)
        val parts = ArrayList<String>()
        var templateDepth = 0
        var bracketDepth = 0
        var parenDepth = 0
        var quote = '\u0000'
        var start = 0
        var index = 0
        while (index < rule.length) {
            val ch = rule[index]
            when {
                quote != '\u0000' -> {
                    if (ch == '\\' && index + 1 < rule.length) {
                        index += 2
                        continue
                    }
                    if (ch == quote) quote = '\u0000'
                    index++
                }
                rule.startsWith("{{", index) -> {
                    templateDepth++
                    index += 2
                }
                rule.startsWith("}}", index) && templateDepth > 0 -> {
                    templateDepth--
                    index += 2
                }
                templateDepth == 0 && (ch == '"' || ch == '\'') -> {
                    quote = ch
                    index++
                }
                templateDepth == 0 && ch == '[' -> {
                    bracketDepth++
                    index++
                }
                templateDepth == 0 && ch == ']' && bracketDepth > 0 -> {
                    bracketDepth--
                    index++
                }
                templateDepth == 0 && ch == '(' -> {
                    parenDepth++
                    index++
                }
                templateDepth == 0 && ch == ')' && parenDepth > 0 -> {
                    parenDepth--
                    index++
                }
                templateDepth == 0 && bracketDepth == 0 && parenDepth == 0 && rule.startsWith(op, index) -> {
                    parts.add(rule.substring(start, index))
                    index += op.length
                    start = index
                }
                else -> index++
            }
        }
        parts.add(rule.substring(start))
        return parts
    }

    private fun <T> interleaveLists(lists: List<List<T>>): List<T> {
        if (lists.isEmpty()) return emptyList()
        if (lists.size == 1) return lists[0]
        val maxLen = lists.maxOf { it.size }
        val result = ArrayList<T>(lists.sumOf { it.size })
        for (row in 0 until maxLen) {
            for (list in lists) {
                if (row < list.size) {
                    result.add(list[row])
                }
            }
        }
        return result
    }

    private fun stripHeaderPrefix(rule: String): String {
        val trimmed = rule.trimStart()
        if (!trimmed.startsWith("@Header:", ignoreCase = true)) return rule
        val braceStart = trimmed.indexOf('{')
        if (braceStart < 0) return rule
        var depth = 0
        var quote = '\u0000'
        for (i in braceStart until trimmed.length) {
            val ch = trimmed[i]
            when {
                quote != '\u0000' -> if (ch == quote && trimmed.getOrNull(i - 1) != '\\') quote = '\u0000'
                ch == '"' || ch == '\'' -> quote = ch
                ch == '{' -> depth++
                ch == '}' -> {
                    depth--
                    if (depth == 0) {
                        return trimmed.substring(i + 1).trimStart()
                    }
                }
            }
        }
        return rule
    }

    private fun containsExecutableJs(rule: String): Boolean {
        return rule.contains("@js:", ignoreCase = true) || rule.contains("<js>", ignoreCase = true)
    }

    private fun cleanListRuleSuffix(rule: String?): String {
        if (rule.isNullOrBlank()) return ""
        if (!containsExecutableJs(rule)) return rule.trim()
        return splitExecutablePipeline(rule).preJsRule
    }

    private fun splitExecutablePipeline(rule: String): ExecutablePipeline {
        val jsScripts = ArrayList<String>()
        var templateDepth = 0
        var firstJsIndex = -1
        var cursor = 0
        while (cursor < rule.length) {
            when {
                rule.startsWith("{{", cursor) -> {
                    templateDepth++
                    cursor += 2
                }
                rule.startsWith("}}", cursor) && templateDepth > 0 -> {
                    templateDepth--
                    cursor += 2
                }
                templateDepth == 0 && rule.startsWith("<js>", cursor, ignoreCase = true) -> {
                    if (firstJsIndex < 0) firstJsIndex = cursor
                    val bodyStart = cursor + 4
                    val closeIdx = rule.indexOf("</js>", bodyStart, ignoreCase = true)
                    if (closeIdx < 0) {
                        jsScripts.add(rule.substring(bodyStart).trim())
                        return ExecutablePipeline(
                            preJsRule = rule.substring(0, firstJsIndex).trim(),
                            jsScripts = jsScripts,
                            postJsFilter = null
                        )
                    }
                    jsScripts.add(rule.substring(bodyStart, closeIdx).trim())
                    cursor = closeIdx + 5
                }
                templateDepth == 0 && rule.startsWith("@js:", cursor, ignoreCase = true) -> {
                    if (firstJsIndex < 0) firstJsIndex = cursor
                    jsScripts.add(rule.substring(cursor + 4).trim())
                    return ExecutablePipeline(
                        preJsRule = rule.substring(0, firstJsIndex).trim(),
                        jsScripts = jsScripts,
                        postJsFilter = null
                    )
                }
                else -> cursor++
            }
        }
        if (firstJsIndex < 0) {
            return ExecutablePipeline(rule.trim(), emptyList(), null)
        }
        val pre = rule.substring(0, firstJsIndex).trim()
        val tailAfterClose = rule.substring(cursor).trim()
        val postFilter = if (tailAfterClose.startsWith("##")) tailAfterClose.removePrefix("##") else null
        return ExecutablePipeline(pre, jsScripts, postFilter)
    }

    private fun extractStandaloneJsTemplateOrLiteral(script: String): String? {
        val trimmed = script.trim()
        if (trimmed.isEmpty()) return null
        BACKTICK_LITERAL.find(trimmed)?.groupValues?.getOrNull(1)?.let { return it }
        evaluateSimpleJsStringConcat(trimmed.removeSuffix(";").trim())?.let { return it }
        return null
    }

    private fun applyLightweightJsTransform(script: String, current: String, hadPreRule: Boolean): String {
        val clean = script.trim().removeSuffix(";").trim()
        if (clean.isEmpty()) return current
        if (hadPreRule && current.isBlank()) return ""

        // 'prefix' + result (+ 'suffix')
        JS_PREFIX_PLUS_RESULT.matchEntire(clean)?.let { m ->
            val prefix = unescapeJsLiteral(m.groupValues[1].ifEmpty { m.groupValues[2] })
            val suffix = unescapeJsLiteral(m.groupValues[3].ifEmpty { m.groupValues[4] })
            return "$prefix$current$suffix"
        }
        // result + 'suffix'
        JS_RESULT_PLUS_SUFFIX.matchEntire(clean)?.let { m ->
            val suffix = unescapeJsLiteral(m.groupValues[1].ifEmpty { m.groupValues[2] })
            return "$current$suffix"
        }
        // result.replace(/pattern/flags, 'replacement')
        JS_RESULT_REPLACE.matchEntire(clean)?.let { m ->
            val pattern = m.groupValues[1]
            val flags = m.groupValues[2]
            val rawRep = unescapeJsLiteral(m.groupValues[3].ifEmpty { m.groupValues[4] })
            val options = HashSet<RegexOption>()
            if ('i' in flags) options.add(RegexOption.IGNORE_CASE)
            if ('m' in flags) options.add(RegexOption.MULTILINE)
            if ('s' in flags) options.add(RegexOption.DOT_MATCHES_ALL)
            val global = 'g' in flags
            return runCatching {
                val regex = Regex(pattern, options)
                val rep = normalizeReplacement(rawRep)
                if (global) regex.replace(current, rep) else regex.replaceFirst(current, rep)
            }.getOrElse { current }
        }
        return current
    }

    private fun unescapeJsLiteral(raw: String): String {
        if ('\\' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '\\' && i + 1 < raw.length) {
                i++
                when (raw[i]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '\\' -> out.append('\\')
                    '\'' -> out.append('\'')
                    '"' -> out.append('"')
                    else -> out.append('\\').append(raw[i])
                }
            } else {
                out.append(raw[i])
            }
            i++
        }
        return out.toString()
    }

    private fun isExplicitJsonPrefix(rule: String): Boolean {
        return rule.trimStart().startsWith("@json:", ignoreCase = true)
    }

    private fun isExplicitXPathPrefix(rule: String): Boolean {
        return rule.trimStart().startsWith("@xpath:", ignoreCase = true)
    }

    private fun normalizeRulePrefix(rule: String): String {
        val value = rule.trim()
        return when {
            value.startsWith("@json:", ignoreCase = true) -> value.substringAfter(":").trim()
            value.startsWith("@xpath:", ignoreCase = true) -> {
                val body = value.substringAfter(":").trim()
                if (body.isNotEmpty() && !XPathLite.isXPathToken(body)) "./$body" else body
            }
            else -> value
        }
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
        return value.startsWith("$")
    }

    private fun normalizeJsonPath(rule: String): String {
        val value = normalizeRulePrefix(rule).substringBefore("##").trim()
        return when {
            value == "$" || value.startsWith("$.") -> value
            value.startsWith("$[") -> "$.${value.substring(1)}"
            value.startsWith(".") -> "$$value"
            value.startsWith("[") -> "$.$value"
            SIMPLE_JSON_FIELD.matches(value) -> "$.$value"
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

    private data class ExecutablePipeline(
        val preJsRule: String,
        val jsScripts: List<String>,
        val postJsFilter: String?
    )

    private data class ParsedSelector(
        val css: String,
        val includeIndexes: List<Int>,
        val excludeIndexes: List<Int>,
        val textQuery: String?,
        val isChildren: Boolean = false,
        val bracketSpec: BracketIndexSpec? = null
    )

    private data class BracketIndexSpec(
        val exclude: Boolean,
        val segments: List<IndexSegment>
    )

    private sealed class IndexSegment {
        data class Single(val index: Int) : IndexSegment()
        data class Slice(val start: Int?, val end: Int?, val step: Int?) : IndexSegment() {
            fun resolve(size: Int): List<Int> {
                if (size <= 0) return emptyList()
                val explicitReverse = (step != null && step < 0) || (start != null && start < 0 && end != null && end >= 0)
                if (explicitReverse) {
                    val s = when {
                        start == null -> size - 1
                        start < 0 -> size + start
                        else -> start.coerceAtMost(size - 1)
                    }
                    val e = when {
                        end == null -> 0
                        end < 0 -> size + end
                        else -> end
                    }
                    if (s < 0 || e >= size || s < e) return emptyList()
                    val stride = kotlin.math.abs(step ?: -1).coerceAtLeast(1)
                    val out = ArrayList<Int>()
                    var i = s.coerceAtMost(size - 1)
                    val floor = e.coerceAtLeast(0)
                    while (i >= floor) {
                        out.add(i)
                        i -= stride
                    }
                    return out
                }

                val s = when {
                    start == null -> 0
                    start < 0 -> (size + start).coerceAtLeast(0)
                    else -> start
                }
                val e = when {
                    end == null -> size - 1
                    end < 0 -> size + end
                    else -> end.coerceAtMost(size - 1)
                }
                if (s >= size || e < 0 || s > e) return emptyList()
                val stride = (step ?: 1).coerceAtLeast(1)
                val out = ArrayList<Int>()
                var i = s
                while (i <= e) {
                    out.add(i)
                    i += stride
                }
                return out
            }
        }
    }

    private sealed class ElementExtractor {
        abstract fun extract(element: Element): String

        object TEXT : ElementExtractor() {
            override fun extract(element: Element): String = element.text()
        }

        object OWN_TEXT : ElementExtractor() {
            override fun extract(element: Element): String = element.ownText()
        }

        object TEXT_NODES : ElementExtractor() {
            override fun extract(element: Element): String =
                element.textNodes().joinToString("\n") { it.text() }
        }

        object HTML : ElementExtractor() {
            override fun extract(element: Element): String =
                if (element.normalName() in OUTER_HTML_ELEMENTS) element.outerHtml() else element.html()
        }

        object ALL : ElementExtractor() {
            override fun extract(element: Element): String = element.outerHtml()
        }

        data class Attr(val name: String, val absolute: Boolean = false) : ElementExtractor() {
            override fun extract(element: Element): String {
                return if (absolute) {
                    element.absUrl(name).ifBlank { element.attr(name) }
                } else {
                    element.attr(name)
                }
            }
        }

        companion object {
            private val OUTER_HTML_ELEMENTS = setOf("img", "br", "hr", "input", "source")
            private val STRICT_ATTR_NAMES = setOf(
                "href",
                "src",
                "data-original",
                "data-src",
                "value",
                "content",
                "alt",
                "_src",
                "onclick",
                "onerror",
                "rel",
                "placeholder",
                "action",
                "init-data"
            )
            private val CONTEXTUAL_ATTR_OR_TAG_NAMES = setOf(
                "title",
                "style",
                "class",
                "id",
                "name"
            )

            fun fromToken(token: String): ElementExtractor? {
                return when (val clean = token.trim()) {
                    "text" -> TEXT
                    "ownText" -> OWN_TEXT
                    "textNodes" -> TEXT_NODES
                    "html" -> HTML
                    "all" -> ALL
                    "abs:href" -> Attr("href", absolute = true)
                    "abs:src" -> Attr("src", absolute = true)
                    in STRICT_ATTR_NAMES -> Attr(clean)
                    else -> if (clean.startsWith("data-", ignoreCase = true) ||
                        clean.startsWith("aria-", ignoreCase = true)
                    ) {
                        Attr(clean)
                    } else {
                        null
                    }
                }
            }

            fun fromTerminalToken(token: String, currentElements: List<Element>): ElementExtractor? {
                fromToken(token)?.let { return it }
                val clean = token.trim()
                val lower = clean.lowercase(Locale.ROOT)
                if (lower in CONTEXTUAL_ATTR_OR_TAG_NAMES && currentElements.any { it.hasAttr(clean) }) {
                    return Attr(clean)
                }
                return null
            }
        }
    }

    companion object {
        private const val RULE_CACHE_MAX_ENTRIES = 256
        private const val FILTER_SEPARATOR = "##"
        private const val STORED_VARIABLE_MARKER = "@get:{"
        private const val TEMPLATE_MARKER = "{{"
        private const val REGEX_GROUP_COUNT_KEY = "__legado_regex_group_count__"
        private const val REGEX_GROUP_PREFIX = "__legado_regex_group_"
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val TEMPLATE = Regex("""\{\{([\s\S]+?)\}\}""")
        private val SINGLE_BRACE_JSON_TEMPLATE = Regex("""(?<!\{)\{(\$[^{}\r\n]+)\}(?!\})""")
        private val REGEX_CAPTURE_REF = Regex("""\$(\d+)""")
        private val STORED_VARIABLE = Regex("""@get:\{([^}]+)\}""")
        private val PUT_ENTRY =
            Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*:\s*(?:"([^"]*)"|'([^']*)'|([^,}]+))""")
        private val JAVA_PUT_BASE_URL = Regex("""java\.put\(["']([^"']+)["']\s*,\s*baseUrl\)""")
        private val STRING_LITERAL = Regex(""""([^"]*)"""")
        private val BACKTICK_LITERAL = Regex("""`([\s\S]*?)`""")
        private val SIMPLE_JSON_FIELD = Regex("""[A-Za-z0-9_\-]+""")
        private val JSON_SLICE_DETECTOR = Regex("""\[-?\d*:-?\d*]""")
        private val TRAILING_JSON_SLICE_REGEX = Regex("""^(.*?)\[(-?\d*:-?\d*)]$""")
        private val BRACKET_QUOTED_KEY_REGEX = Regex("""\[['"]([A-Za-z0-9_\-]+)['"]]""")
        private val BASE_URL_MATCH = Regex("""baseUrl\.match\(/(.+)/\)\[(\d+)]""")
        private val JAVA_GET = Regex("""java\.get(?:String)?\(["']([^"']+)["']\)""")
        private val BOOK_VARIABLE_DEFAULT =
            Regex("""String\(book\.getVariable\(['"]([^'"]+)['"]\)\)\s*\|\|\s*['"]([^'"]*)['"]""")
        private val SELECTOR_BRACKET_INDEX_PATTERN =
            Regex("""^(.+?)\.?(!?)\[(!?(?:-?\d+|[-0-9]*:[-0-9:]*)(?:,\s*(?:-?\d+|[-0-9]*:[-0-9:]*))*)?]$""")
        private val SELECTOR_EXCLUDE_PATTERN = Regex("""^(.+)!(-?\d+(?:[:,]-?\d+)*)$""")
        private val SELECTOR_INCLUDE_PATTERN = Regex("""^(.+)\.(-?\d+(?:[:,]-?\d+)*)$""")
        private val JS_PREFIX_PLUS_RESULT = Regex(
            """^(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")\s*\+\s*result(?:\s*\+\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)"))?$"""
        )
        private val JS_RESULT_PLUS_SUFFIX = Regex(
            """^result\s*\+\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")$"""
        )
        private val JS_RESULT_REPLACE = Regex(
            """^(?:result\s*=\s*)?result\.replace\(\s*/((?:\\.|[^/\\])+)/([gimsuy]*)\s*,\s*(?:'((?:\\.|[^'\\])*)'|"((?:\\.|[^"\\])*)")\s*\)$"""
        )
    }
}

private object XPathLite {
    private val OUTER_HTML_ELEMENTS = setOf("img", "br", "hr", "input", "source")
    private val LAST_OFFSET_REGEX = Regex("""^last\(\)\s*-\s*(\d+)$""")
    private val POSITION_CMP_REGEX = Regex("""^position\(\)\s*(>=|<=|!=|=|>|<)\s*(\d+)$""")
    private val FUNC_CALL_REGEX = Regex("""^([a-zA-Z_-]+)\(([\s\S]*)\)$""")

    fun isXPathToken(raw: String): Boolean {
        val trimmed = raw.trim()
        return trimmed.startsWith("//") ||
            trimmed.startsWith("./") ||
            trimmed.startsWith("../") ||
            trimmed.startsWith("/html", ignoreCase = true) ||
            trimmed.startsWith("/body", ignoreCase = true) ||
            trimmed.startsWith("(//") ||
            trimmed.startsWith("(./")
    }

    fun hasTerminalExtraction(raw: String): Boolean {
        return runCatching {
            splitUnionBranches(raw).any { branch ->
                val unwrapped = unwrapGroupedIndex(branch.trim()).first
                val steps = parseSteps(unwrapped)
                steps.lastOrNull()?.isTerminalExtractor == true
            }
        }.getOrDefault(false)
    }

    fun selectElements(parents: List<Element>, rawXPath: String): List<Element> {
        return runCatching {
            val result = LinkedHashSet<Element>()
            splitUnionBranches(rawXPath).forEach { branch ->
                val (coreExpr, groupPredicate) = unwrapGroupedIndex(branch.trim())
                val steps = parseSteps(coreExpr).filter { !it.isTerminalExtractor }
                if (steps.isEmpty()) return@forEach
                var matched = evaluateElementSteps(parents, steps)
                if (groupPredicate != null) {
                    matched = applyPositionalPredicate(matched, groupPredicate)
                }
                result.addAll(matched)
            }
            result.toList()
        }.getOrDefault(emptyList())
    }

    fun evaluateStringList(parents: List<Element>, rawXPath: String): List<String> {
        return runCatching {
            val outputs = ArrayList<String>()
            splitUnionBranches(rawXPath).forEach { branch ->
                val (coreExpr, groupPredicate) = unwrapGroupedIndex(branch.trim())
                val steps = parseSteps(coreExpr)
                if (steps.isEmpty()) return@forEach
                val lastStep = steps.last()
                val elementSteps = if (lastStep.isTerminalExtractor) steps.dropLast(1) else steps
                var elements = if (elementSteps.isEmpty()) parents else evaluateElementSteps(parents, elementSteps)
                if (groupPredicate != null && !lastStep.isTerminalExtractor) {
                    elements = applyPositionalPredicate(elements, groupPredicate)
                }
                if (elements.isEmpty()) return@forEach
                var values = elements.mapNotNull { el ->
                    extractTerminalValue(el, lastStep).takeIf { it.isNotBlank() }
                }
                if (groupPredicate != null && lastStep.isTerminalExtractor) {
                    values = applyPositionalPredicateGeneric(values, groupPredicate)
                }
                outputs.addAll(values)
            }
            outputs
        }.getOrDefault(emptyList())
    }

    private fun extractTerminalValue(element: Element, lastStep: XPathStep): String {
        if (!lastStep.isTerminalExtractor) {
            return element.text()
        }
        val test = lastStep.nodeTest
        return when {
            test.startsWith("@") -> {
                val attrName = test.removePrefix("@").removeSuffix("()").trim()
                element.attr(attrName)
            }
            test == "text()" -> {
                if (lastStep.axis == Axis.DESCENDANT) {
                    element.text()
                } else {
                    element.textNodes()
                        .map { it.text().trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                }
            }
            test == "allText()" -> element.text()
            test == "ownText()" -> element.ownText()
            test == "html()" -> {
                if (element.normalName() in OUTER_HTML_ELEMENTS) element.outerHtml() else element.html()
            }
            test == "outerHtml()" || test == "all()" -> element.outerHtml()
            else -> element.text()
        }
    }

    private fun evaluateElementSteps(initial: List<Element>, steps: List<XPathStep>): List<Element> {
        var current = initial
        for (step in steps) {
            if (current.isEmpty()) return emptyList()
            current = evaluateSingleElementStep(current, step)
        }
        return current
    }

    private fun evaluateSingleElementStep(parents: List<Element>, step: XPathStep): List<Element> {
        return when (step.axis) {
            Axis.SELF -> {
                val filtered = parents.filter { matchesNonPositional(it, step) }
                applyAllPositionalPredicates(filtered, step.predicates)
            }
            Axis.PARENT -> {
                val pSet = LinkedHashSet<Element>()
                parents.forEach { el ->
                    val p = el.parent()
                    if (p != null && p !is Document && matchesNonPositional(p, step)) {
                        pSet.add(p)
                    }
                }
                applyAllPositionalPredicates(pSet.toList(), step.predicates)
            }
            Axis.ANCESTOR -> {
                val collected = LinkedHashSet<Element>()
                parents.forEach { el ->
                    val ancestors = ArrayList<Element>()
                    var p = el.parent()
                    while (p != null && p !is Document) {
                        if (matchesNonPositional(p, step)) ancestors.add(p)
                        p = p.parent()
                    }
                    collected.addAll(applyAllPositionalPredicates(ancestors, step.predicates))
                }
                collected.toList()
            }
            Axis.CHILD -> {
                val collected = LinkedHashSet<Element>()
                parents.forEach { parent ->
                    val baseParent = if (parent is Document && step.nodeTest.equals("html", ignoreCase = true)) {
                        parent
                    } else {
                        parent
                    }
                    var children = baseParent.children().filter { matchesNonPositional(it, step) }
                    children = applyAllPositionalPredicates(children, step.predicates)
                    collected.addAll(children)
                }
                collected.toList()
            }
            Axis.DESCENDANT -> {
                val collected = LinkedHashSet<Element>()
                parents.forEach { parent ->
                    parent.getAllElements().forEach { candidate ->
                        if (candidate !== parent && candidate !is Document && matchesNonPositional(candidate, step)) {
                            collected.add(candidate)
                        }
                    }
                }
                applyAllPositionalPredicates(collected.toList(), step.predicates)
            }
            Axis.FOLLOWING_SIBLING -> {
                val collected = LinkedHashSet<Element>()
                parents.forEach { el ->
                    val siblings = el.parent()?.children() ?: return@forEach
                    val pos = siblings.indexOf(el)
                    if (pos >= 0 && pos + 1 < siblings.size) {
                        var after = siblings.subList(pos + 1, siblings.size).filter { matchesNonPositional(it, step) }
                        after = applyAllPositionalPredicates(after, step.predicates)
                        collected.addAll(after)
                    }
                }
                collected.toList()
            }
            Axis.PRECEDING_SIBLING -> {
                val collected = LinkedHashSet<Element>()
                parents.forEach { el ->
                    val siblings = el.parent()?.children() ?: return@forEach
                    val pos = siblings.indexOf(el)
                    if (pos > 0) {
                        // XPath preceding-sibling:: axis numbers 1 as the closest preceding sibling
                        var beforeReverse = siblings.subList(0, pos).asReversed().filter { matchesNonPositional(it, step) }
                        beforeReverse = applyAllPositionalPredicates(beforeReverse, step.predicates)
                        collected.addAll(beforeReverse.asReversed())
                    }
                }
                collected.toList()
            }
            Axis.FOLLOWING -> {
                val collected = LinkedHashSet<Element>()
                parents.forEach { el ->
                    val root = el.ownerDocument() ?: el.parents().lastOrNull() ?: return@forEach
                    val descendants = el.getAllElements().toHashSet()
                    val all = root.getAllElements()
                    val startIdx = all.indexOf(el)
                    if (startIdx >= 0 && startIdx + 1 < all.size) {
                        var following = all.subList(startIdx + 1, all.size)
                            .filter { it !is Document && it !in descendants && matchesNonPositional(it, step) }
                        following = applyAllPositionalPredicates(following, step.predicates)
                        collected.addAll(following)
                    }
                }
                collected.toList()
            }
        }
    }

    private fun matchesNonPositional(element: Element, step: XPathStep): Boolean {
        val tag = step.nodeTest
        if (tag != "*" && tag != "node()" && tag.isNotEmpty() && !element.normalName().equals(tag, ignoreCase = true)) {
            return false
        }
        val isWildcard = tag == "*" || tag == "node()" || tag.isEmpty()
        for (pred in step.predicates) {
            if (isPositionalPredicate(pred)) continue
            if (!matchesBooleanPredicate(element, pred, isWildcard)) return false
        }
        return true
    }

    private fun applyAllPositionalPredicates(elements: List<Element>, predicates: List<String>): List<Element> {
        var list = elements
        for (pred in predicates) {
            if (isPositionalPredicate(pred)) {
                list = applyPositionalPredicate(list, pred)
            }
        }
        return list
    }

    private fun applyPositionalPredicate(elements: List<Element>, predicate: String): List<Element> {
        return applyPositionalPredicateGeneric(elements, predicate)
    }

    private fun <T> applyPositionalPredicateGeneric(items: List<T>, predicate: String): List<T> {
        val trimmed = predicate.trim()
        trimmed.toIntOrNull()?.let { indexValue ->
            return if (indexValue >= 1) {
                if (indexValue <= items.size) listOf(items[indexValue - 1]) else emptyList()
            } else if (indexValue < 0) {
                // Legado JXDocument negative XPath index extension (e.g. //dt[-1] -> last element)
                val actual = items.size + indexValue
                if (actual in items.indices) listOf(items[actual]) else emptyList()
            } else {
                emptyList()
            }
        }
        if (trimmed == "last()") {
            return items.lastOrNull()?.let(::listOf) ?: emptyList()
        }
        LAST_OFFSET_REGEX.matchEntire(trimmed)?.let { m ->
            val offset = m.groupValues[1].toIntOrNull() ?: return emptyList()
            val idx = items.size - 1 - offset
            return if (idx in items.indices) listOf(items[idx]) else emptyList()
        }
        POSITION_CMP_REGEX.matchEntire(trimmed)?.let { m ->
            val op = m.groupValues[1]
            val target = m.groupValues[2].toIntOrNull() ?: return emptyList()
            return items.filterIndexed { index, _ ->
                val pos = index + 1
                when (op) {
                    ">" -> pos > target
                    ">=" -> pos >= target
                    "<" -> pos < target
                    "<=" -> pos <= target
                    "=" -> pos == target
                    "!=" -> pos != target
                    else -> false
                }
            }
        }
        return items
    }

    private fun isPositionalPredicate(predicate: String): Boolean {
        val trimmed = predicate.trim()
        return trimmed.toIntOrNull() != null ||
            trimmed == "last()" ||
            LAST_OFFSET_REGEX.matches(trimmed) ||
            POSITION_CMP_REGEX.matches(trimmed)
    }

    private fun matchesBooleanPredicate(element: Element, rawPredicate: String, isWildcardTag: Boolean): Boolean {
        val pred = stripOuterParens(rawPredicate.trim())
        splitLogicalOperator(pred, "or")?.let { parts ->
            return parts.any { matchesBooleanPredicate(element, it, isWildcardTag) }
        }
        splitLogicalOperator(pred, "and")?.let { parts ->
            return parts.all { matchesBooleanPredicate(element, it, isWildcardTag) }
        }
        val funcMatch = FUNC_CALL_REGEX.matchEntire(pred)
        if (funcMatch != null) {
            val fnName = funcMatch.groupValues[1].lowercase(Locale.ROOT)
            val argsRaw = funcMatch.groupValues[2]
            when (fnName) {
                "not" -> return !matchesBooleanPredicate(element, argsRaw, isWildcardTag)
                "contains" -> {
                    val (lhs, rhs) = splitTwoArgs(argsRaw) ?: return false
                    val expected = evaluateScalarExpr(element, rhs)
                    val lhsTrimmed = lhs.trim()
                    if (isWildcardTag && (lhsTrimmed == "text()" || lhsTrimmed == "." || lhsTrimmed == "string()")) {
                        return element.ownText().contains(expected) ||
                            (element.text().contains(expected) &&
                                element.children().none { it.text().contains(expected) })
                    }
                    return evaluateScalarExpr(element, lhs).contains(expected)
                }
                "starts-with" -> {
                    val (lhs, rhs) = splitTwoArgs(argsRaw) ?: return false
                    return evaluateScalarExpr(element, lhs).startsWith(evaluateScalarExpr(element, rhs))
                }
                "ends-with" -> {
                    val (lhs, rhs) = splitTwoArgs(argsRaw) ?: return false
                    return evaluateScalarExpr(element, lhs).endsWith(evaluateScalarExpr(element, rhs))
                }
            }
        }
        findComparisonOperator(pred)?.let { (opPos, op) ->
            val lhs = pred.substring(0, opPos).trim()
            val rhs = pred.substring(opPos + op.length).trim()
            val rhsVal = evaluateScalarExpr(element, rhs)
            return if (op == "!=") {
                evaluateScalarExpr(element, lhs) != rhsVal
            } else {
                if (lhs == "text()" || lhs == ".") {
                    element.ownText().trim() == rhsVal || element.text().trim() == rhsVal
                } else {
                    evaluateScalarExpr(element, lhs) == rhsVal
                }
            }
        }
        if (pred.startsWith("@")) {
            val attrName = pred.removePrefix("@").trim()
            return attrName.isNotEmpty() && element.hasAttr(attrName)
        }
        if (pred == "text()") {
            return element.ownText().isNotBlank()
        }
        // Child-tag existence predicate, e.g. //div[a] or //dl[dt]
        if (SIMPLE_CHILD_TAG_PREDICATE.matches(pred)) {
            return element.children().any { it.normalName().equals(pred, ignoreCase = true) }
        }
        return false
    }

    private fun evaluateScalarExpr(element: Element, rawExpr: String): String {
        val expr = rawExpr.trim()
        if ((expr.startsWith("\"") && expr.endsWith("\"") && expr.length >= 2) ||
            (expr.startsWith("'") && expr.endsWith("'") && expr.length >= 2)
        ) {
            return expr.substring(1, expr.length - 1)
        }
        if (expr.startsWith("@")) {
            return element.attr(expr.removePrefix("@").trim())
        }
        if (expr == "text()" || expr == "." || expr == "string()" || expr == "allText()") {
            return element.text()
        }
        val fn = FUNC_CALL_REGEX.matchEntire(expr)
        if (fn != null && fn.groupValues[1].equals("normalize-space", ignoreCase = true)) {
            val inner = fn.groupValues[2].trim()
            val base = if (inner.isEmpty()) element.text() else evaluateScalarExpr(element, inner)
            return base.trim().replace(Regex("""\s+"""), " ")
        }
        return expr
    }

    private fun stripOuterParens(expr: String): String {
        if (!expr.startsWith("(") || !expr.endsWith(")")) return expr
        var depth = 0
        var quote = '\u0000'
        for (i in expr.indices) {
            val ch = expr[i]
            when {
                quote != '\u0000' -> if (ch == quote) quote = '\u0000'
                ch == '"' || ch == '\'' -> quote = ch
                ch == '(' -> depth++
                ch == ')' -> {
                    depth--
                    if (depth == 0 && i < expr.lastIndex) return expr
                }
            }
        }
        return if (depth == 0) expr.substring(1, expr.length - 1).trim() else expr
    }

    private fun unwrapGroupedIndex(expr: String): Pair<String, String?> {
        if (!expr.startsWith("(") || !expr.endsWith("]")) return expr to null
        var parenDepth = 0
        var quote = '\u0000'
        var closeParenIdx = -1
        for (i in expr.indices) {
            val ch = expr[i]
            when {
                quote != '\u0000' -> if (ch == quote) quote = '\u0000'
                ch == '"' || ch == '\'' -> quote = ch
                ch == '(' -> parenDepth++
                ch == ')' -> {
                    parenDepth--
                    if (parenDepth == 0) {
                        closeParenIdx = i
                        break
                    }
                }
            }
        }
        if (closeParenIdx <= 1) return expr to null
        val tail = expr.substring(closeParenIdx + 1).trim()
        if (tail.startsWith("[") && tail.endsWith("]") && '[' !in tail.substring(1, tail.length - 1)) {
            val inner = expr.substring(1, closeParenIdx).trim()
            val pred = tail.substring(1, tail.length - 1).trim()
            if (isPositionalPredicate(pred)) {
                return inner to pred
            }
        }
        return expr to null
    }

    private fun splitUnionBranches(raw: String): List<String> {
        if ('|' !in raw) return listOf(raw)
        val branches = ArrayList<String>()
        var bracketDepth = 0
        var parenDepth = 0
        var quote = '\u0000'
        var start = 0
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            when {
                quote != '\u0000' -> if (ch == quote) quote = '\u0000'
                ch == '"' || ch == '\'' -> quote = ch
                ch == '[' -> bracketDepth++
                ch == ']' && bracketDepth > 0 -> bracketDepth--
                ch == '(' -> parenDepth++
                ch == ')' && parenDepth > 0 -> parenDepth--
                ch == '|' && bracketDepth == 0 && parenDepth == 0 -> {
                    if (i + 1 < raw.length && raw[i + 1] == '|') {
                        i += 2
                        continue
                    }
                    val part = raw.substring(start, i).trim()
                    if (part.isNotEmpty()) branches.add(part)
                    start = i + 1
                }
            }
            i++
        }
        val tail = raw.substring(start).trim()
        if (tail.isNotEmpty()) branches.add(tail)
        return branches
    }

    private fun splitLogicalOperator(expr: String, opWord: String): List<String>? {
        val token = " $opWord "
        if (!expr.contains(token, ignoreCase = true)) return null
        val parts = ArrayList<String>()
        var parenDepth = 0
        var bracketDepth = 0
        var quote = '\u0000'
        var start = 0
        var i = 0
        while (i <= expr.length - token.length) {
            val ch = expr[i]
            when {
                quote != '\u0000' -> if (ch == quote) quote = '\u0000'
                ch == '"' || ch == '\'' -> quote = ch
                ch == '(' -> parenDepth++
                ch == ')' && parenDepth > 0 -> parenDepth--
                ch == '[' -> bracketDepth++
                ch == ']' && bracketDepth > 0 -> bracketDepth--
                parenDepth == 0 && bracketDepth == 0 && expr.regionMatches(i, token, 0, token.length, ignoreCase = true) -> {
                    parts.add(expr.substring(start, i).trim())
                    i += token.length
                    start = i
                    continue
                }
            }
            i++
        }
        if (parts.isEmpty()) return null
        parts.add(expr.substring(start).trim())
        return parts
    }

    private fun splitTwoArgs(argsRaw: String): Pair<String, String>? {
        var parenDepth = 0
        var quote = '\u0000'
        for (i in argsRaw.indices) {
            val ch = argsRaw[i]
            when {
                quote != '\u0000' -> if (ch == quote) quote = '\u0000'
                ch == '"' || ch == '\'' -> quote = ch
                ch == '(' -> parenDepth++
                ch == ')' && parenDepth > 0 -> parenDepth--
                ch == ',' && parenDepth == 0 -> {
                    return argsRaw.substring(0, i).trim() to argsRaw.substring(i + 1).trim()
                }
            }
        }
        return null
    }

    private fun findComparisonOperator(pred: String): Pair<Int, String>? {
        var parenDepth = 0
        var quote = '\u0000'
        var i = 0
        while (i < pred.length) {
            val ch = pred[i]
            when {
                quote != '\u0000' -> if (ch == quote) quote = '\u0000'
                ch == '"' || ch == '\'' -> quote = ch
                ch == '(' -> parenDepth++
                ch == ')' && parenDepth > 0 -> parenDepth--
                parenDepth == 0 && ch == '!' && i + 1 < pred.length && pred[i + 1] == '=' -> return i to "!="
                parenDepth == 0 && ch == '=' -> return i to "="
            }
            i++
        }
        return null
    }

    private fun parseSteps(rawExpr: String): List<XPathStep> {
        var expr = rawExpr.trim()
        if (expr.startsWith(".//")) {
            expr = expr.removePrefix(".")
        } else if (expr.startsWith("./")) {
            expr = expr.removePrefix(".")
        }
        val steps = ArrayList<XPathStep>()
        var i = 0
        while (i < expr.length) {
            while (i < expr.length && expr[i].isWhitespace()) i++
            if (i >= expr.length) break
            var axis = when {
                expr.startsWith("//", i) -> {
                    i += 2
                    Axis.DESCENDANT
                }
                expr[i] == '/' -> {
                    i += 1
                    Axis.CHILD
                }
                else -> Axis.CHILD
            }
            while (i < expr.length && expr[i].isWhitespace()) i++
            val nodeStart = i
            var parenDepth = 0
            while (i < expr.length) {
                val ch = expr[i]
                if (ch == '(') parenDepth++
                else if (ch == ')' && parenDepth > 0) parenDepth--
                else if (parenDepth == 0 && (ch == '/' || ch == '[')) break
                i++
            }
            var nodeTest = expr.substring(nodeStart, i).trim()
            if (nodeTest.contains("::")) {
                val axisName = nodeTest.substringBefore("::").trim().lowercase(Locale.ROOT)
                nodeTest = nodeTest.substringAfter("::").trim()
                axis = when (axisName) {
                    "following-sibling" -> Axis.FOLLOWING_SIBLING
                    "preceding-sibling" -> Axis.PRECEDING_SIBLING
                    "following" -> Axis.FOLLOWING
                    "parent" -> Axis.PARENT
                    "ancestor", "ancestor-or-self" -> Axis.ANCESTOR
                    "descendant", "descendant-or-self" -> Axis.DESCENDANT
                    "self" -> Axis.SELF
                    "attribute" -> {
                        nodeTest = "@$nodeTest"
                        axis
                    }
                    else -> Axis.CHILD
                }
            }
            val predicates = ArrayList<String>()
            while (i < expr.length && expr[i] == '[') {
                val predStart = i + 1
                var bracketDepth = 1
                var quote = '\u0000'
                i++
                while (i < expr.length && bracketDepth > 0) {
                    val ch = expr[i]
                    when {
                        quote != '\u0000' -> if (ch == quote) quote = '\u0000'
                        ch == '"' || ch == '\'' -> quote = ch
                        ch == '[' -> bracketDepth++
                        ch == ']' -> bracketDepth--
                    }
                    i++
                }
                val predEnd = (i - 1).coerceAtLeast(predStart)
                val pred = expr.substring(predStart, predEnd).trim()
                if (pred.isNotEmpty()) predicates.add(pred)
            }
            when (nodeTest) {
                ".." -> steps.add(XPathStep(Axis.PARENT, "*", predicates))
                "." -> if (predicates.isNotEmpty()) steps.add(XPathStep(Axis.SELF, "*", predicates))
                else -> if (nodeTest.isNotEmpty() || predicates.isNotEmpty()) {
                    steps.add(XPathStep(axis, nodeTest.ifEmpty { "*" }, predicates))
                }
            }
        }
        return steps
    }

    private val SIMPLE_CHILD_TAG_PREDICATE = Regex("""^[a-zA-Z][a-zA-Z0-9_-]*$""")

    private enum class Axis {
        CHILD,
        DESCENDANT,
        PARENT,
        ANCESTOR,
        SELF,
        FOLLOWING_SIBLING,
        PRECEDING_SIBLING,
        FOLLOWING
    }

    private data class XPathStep(
        val axis: Axis,
        val nodeTest: String,
        val predicates: List<String>
    ) {
        val isTerminalExtractor: Boolean
            get() = nodeTest.startsWith("@") ||
                nodeTest == "text()" ||
                nodeTest == "allText()" ||
                nodeTest == "ownText()" ||
                nodeTest == "html()" ||
                nodeTest == "outerHtml()" ||
                nodeTest == "all()"
    }
}
