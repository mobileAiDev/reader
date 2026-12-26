package com.ldp.reader.sourceengine.legado

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object HttpCharsetSupport {
    private val HTML_META_CHARSET_REGEX = Regex(
        """(?i)<meta\b[^>]+charset\s*=\s*["']?\s*([A-Za-z0-9_\-]+)"""
    )
    private val GB18030_CHARSET: Charset by lazy(LazyThreadSafetyMode.PUBLICATION) {
        runCatching { Charset.forName("GB18030") }
            .recoverCatching { Charset.forName("GBK") }
            .getOrDefault(Charsets.UTF_8)
    }

    fun parseCharsetOrNull(raw: String?): Charset? {
        val cleaned = raw?.trim()?.trim('"', '\'')?.takeIf { it.isNotEmpty() } ?: return null
        val normalized = when (cleaned.lowercase(Locale.ROOT)) {
            "gbk", "gb2312", "gb_2312", "gb2312-80", "gb_2312-80", "x-euc-cn", "euc-cn", "ms936", "cp936" -> "GB18030"
            "utf8" -> "UTF-8"
            else -> cleaned
        }
        return runCatching { Charset.forName(normalized) }.getOrNull()
    }

    fun resolveRequestBodyCharset(
        body: String,
        explicitContentType: String?,
        requestCharset: String?
    ): Charset {
        val headerCharset = explicitContentType?.let(::contentTypeCharset)?.let(::parseCharsetOrNull)
        if (headerCharset != null) return headerCharset
        if (isJsonPayload(body) && explicitContentType.isNullOrBlank()) {
            return Charsets.UTF_8
        }
        return parseCharsetOrNull(requestCharset) ?: Charsets.UTF_8
    }

    fun resolveRequestContentType(
        body: String,
        explicitContentType: String?,
        requestCharset: String?
    ): String {
        if (!explicitContentType.isNullOrBlank()) return explicitContentType
        if (isJsonPayload(body)) return "application/json; charset=UTF-8"
        val charset = parseCharsetOrNull(requestCharset) ?: Charsets.UTF_8
        return "application/x-www-form-urlencoded; charset=${charset.name()}"
    }

    fun decodeBody(
        bytes: ByteArray,
        contentTypeHeader: String?,
        requestCharset: String?
    ): String {
        if (bytes.isEmpty()) return ""
        detectBom(bytes)?.let { (charset, offset) ->
            return String(bytes, offset, bytes.size - offset, charset)
        }
        val headerCharset = contentTypeHeader?.let(::contentTypeCharset)?.let(::parseCharsetOrNull)
        if (headerCharset != null) {
            return String(bytes, headerCharset)
        }
        val metaCharset = htmlCharset(bytes)?.let(::parseCharsetOrNull)
        if (metaCharset != null) {
            return String(bytes, metaCharset)
        }
        val chosenCharset = when (inspectUtf8Validity(bytes)) {
            Utf8Validity.VALID_MULTIBYTE -> Charsets.UTF_8
            Utf8Validity.INVALID_MULTIBYTE -> {
                parseCharsetOrNull(requestCharset)
                    ?.takeIf { it != Charsets.UTF_8 }
                    ?: GB18030_CHARSET
            }
            Utf8Validity.PURE_ASCII -> parseCharsetOrNull(requestCharset) ?: Charsets.UTF_8
        }
        return String(bytes, chosenCharset)
    }

    fun contentTypeCharset(contentType: String): String? {
        return contentType
            .split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("charset", ignoreCase = true) && it.contains("=") }
            ?.substringAfter("=")
            ?.trim()
            ?.trim('"', '\'')
            ?.ifBlank { null }
    }

    fun htmlCharset(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        return HTML_META_CHARSET_REGEX
            .find(head)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.ifBlank { null }
    }

    private fun isJsonPayload(body: String): Boolean {
        val trimmed = body.trimStart()
        return trimmed.startsWith("{") || trimmed.startsWith("[")
    }

    private fun detectBom(bytes: ByteArray): Pair<Charset, Int>? {
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return Charsets.UTF_8 to 3
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE to 2
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE to 2
        }
        return null
    }

    private fun inspectUtf8Validity(bytes: ByteArray): Utf8Validity {
        var hasMultiByte = false
        var i = 0
        val size = bytes.size
        while (i < size) {
            val b0 = bytes[i].toInt() and 0xFF
            if (b0 <= 0x7F) {
                i++
                continue
            }
            hasMultiByte = true
            when {
                b0 in 0xC2..0xDF -> {
                    if (i + 1 >= size) return Utf8Validity.INVALID_MULTIBYTE
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    if (b1 !in 0x80..0xBF) return Utf8Validity.INVALID_MULTIBYTE
                    i += 2
                }
                b0 == 0xE0 -> {
                    if (i + 2 >= size) return Utf8Validity.INVALID_MULTIBYTE
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    if (b1 !in 0xA0..0xBF || b2 !in 0x80..0xBF) return Utf8Validity.INVALID_MULTIBYTE
                    i += 3
                }
                b0 in 0xE1..0xEC || b0 in 0xEE..0xEF -> {
                    if (i + 2 >= size) return Utf8Validity.INVALID_MULTIBYTE
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    if (b1 !in 0x80..0xBF || b2 !in 0x80..0xBF) return Utf8Validity.INVALID_MULTIBYTE
                    i += 3
                }
                b0 == 0xED -> {
                    if (i + 2 >= size) return Utf8Validity.INVALID_MULTIBYTE
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    if (b1 !in 0x80..0x9F || b2 !in 0x80..0xBF) return Utf8Validity.INVALID_MULTIBYTE
                    i += 3
                }
                b0 == 0xF0 -> {
                    if (i + 3 >= size) return Utf8Validity.INVALID_MULTIBYTE
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    val b3 = bytes[i + 3].toInt() and 0xFF
                    if (b1 !in 0x90..0xBF || b2 !in 0x80..0xBF || b3 !in 0x80..0xBF) {
                        return Utf8Validity.INVALID_MULTIBYTE
                    }
                    i += 4
                }
                b0 in 0xF1..0xF3 -> {
                    if (i + 3 >= size) return Utf8Validity.INVALID_MULTIBYTE
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    val b3 = bytes[i + 3].toInt() and 0xFF
                    if (b1 !in 0x80..0xBF || b2 !in 0x80..0xBF || b3 !in 0x80..0xBF) {
                        return Utf8Validity.INVALID_MULTIBYTE
                    }
                    i += 4
                }
                b0 == 0xF4 -> {
                    if (i + 3 >= size) return Utf8Validity.INVALID_MULTIBYTE
                    val b1 = bytes[i + 1].toInt() and 0xFF
                    val b2 = bytes[i + 2].toInt() and 0xFF
                    val b3 = bytes[i + 3].toInt() and 0xFF
                    if (b1 !in 0x80..0x8F || b2 !in 0x80..0xBF || b3 !in 0x80..0xBF) {
                        return Utf8Validity.INVALID_MULTIBYTE
                    }
                    i += 4
                }
                else -> return Utf8Validity.INVALID_MULTIBYTE
            }
        }
        return if (hasMultiByte) Utf8Validity.VALID_MULTIBYTE else Utf8Validity.PURE_ASCII
    }

    private enum class Utf8Validity {
        PURE_ASCII,
        VALID_MULTIBYTE,
        INVALID_MULTIBYTE
    }
}

class JdkHttpFetcher(
    private val connectTimeoutMillis: Int = 10000,
    private val readTimeoutMillis: Int = 15000
) : HttpFetcher {
    private val hostCookies = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    override fun fetch(request: HttpRequest): HttpResponse {
        var currentUrl = request.url
        var currentMethod = request.method.uppercase(Locale.ROOT)
        var currentBody = request.body
        val initialHost = runCatching { URL(request.url).host.lowercase(Locale.ROOT) }.getOrDefault("")
        var bodyConvertedToGet = false

        for (hop in 0..MAX_REDIRECTS) {
            val urlObj = URL(currentUrl)
            val currentHost = urlObj.host.lowercase(Locale.ROOT)
            val sameHostAsInitial = currentHost.isNotEmpty() && currentHost == initialHost
            val connection = urlObj.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMillis
            connection.readTimeout = readTimeoutMillis
            connection.requestMethod = currentMethod
            connection.setRequestProperty(
                "User-Agent",
                request.headers["User-Agent"]
                    ?: request.headers["user-agent"]
                    ?: DEFAULT_USER_AGENT
            )
            connection.setRequestProperty("Accept", "*/*")

            var explicitContentType: String? = null
            var explicitCookie: String? = null
            request.headers.forEach { (name, value) ->
                if (name.isBlank() || value.isBlank()) return@forEach
                if (name.equals("Cookie", ignoreCase = true)) {
                    if (sameHostAsInitial) explicitCookie = value
                    return@forEach
                }
                if (!sameHostAsInitial &&
                    (name.equals("Host", ignoreCase = true) || name.equals("Authorization", ignoreCase = true))
                ) {
                    return@forEach
                }
                if (bodyConvertedToGet &&
                    (name.equals("Content-Type", ignoreCase = true) || name.equals("Content-Length", ignoreCase = true))
                ) {
                    return@forEach
                }
                if (name.equals("Content-Type", ignoreCase = true)) {
                    explicitContentType = value
                }
                connection.setRequestProperty(name, value)
            }

            buildCookieHeader(currentHost, explicitCookie)?.let { cookieHeader ->
                connection.setRequestProperty("Cookie", cookieHeader)
            }

            currentBody?.let { body ->
                connection.doOutput = true
                val contentType = HttpCharsetSupport.resolveRequestContentType(
                    body = body,
                    explicitContentType = explicitContentType,
                    requestCharset = request.charset
                )
                if (explicitContentType.isNullOrBlank()) {
                    connection.setRequestProperty("Content-Type", contentType)
                }
                val bodyCharset = HttpCharsetSupport.resolveRequestBodyCharset(
                    body = body,
                    explicitContentType = explicitContentType,
                    requestCharset = request.charset
                )
                val bytes = body.toByteArray(bodyCharset)
                connection.outputStream.use { it.write(bytes) }
            }

            val status = connection.responseCode
            harvestSetCookies(currentHost, connection.headerFields)

            if (status in REDIRECT_STATUS_CODES) {
                val location = findHeaderCaseInsensitive(connection.headerFields, "Location")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                closeQuietly(connection)
                if (location != null) {
                    if (hop >= MAX_REDIRECTS) {
                        throw IllegalStateException("Too many redirects ($MAX_REDIRECTS) from ${request.url}")
                    }
                    val targetUrl = URL(connection.url, location)
                    val protocol = targetUrl.protocol.lowercase(Locale.ROOT)
                    if (protocol != "http" && protocol != "https") {
                        throw IllegalStateException("Unsupported redirect protocol: $targetUrl")
                    }
                    currentUrl = targetUrl.toString()
                    if ((status == 302 || status == 303 || status == 301) &&
                        !currentMethod.equals("GET", ignoreCase = true) &&
                        !currentMethod.equals("HEAD", ignoreCase = true)
                    ) {
                        if (status == 302 || status == 303 || currentMethod.equals("POST", ignoreCase = true)) {
                            currentMethod = "GET"
                            currentBody = null
                            bodyConvertedToGet = true
                        }
                    }
                    continue
                }
            }

            val stream = if (status in 200..399) {
                connection.inputStream
            } else {
                connection.errorStream ?: connection.inputStream
            }
            val bytes = stream?.use { input ->
                val output = ByteArrayOutputStream()
                input.copyTo(output)
                output.toByteArray()
            } ?: ByteArray(0)
            if (status !in 200..399) {
                throw IllegalStateException("HTTP $status ${connection.url}")
            }
            val decoded = HttpCharsetSupport.decodeBody(
                bytes = bytes,
                contentTypeHeader = connection.contentType,
                requestCharset = request.charset
            )
            return HttpResponse(connection.url.toString(), decoded)
        }

        throw IllegalStateException("Too many redirects ($MAX_REDIRECTS) from ${request.url}")
    }

    private fun harvestSetCookies(host: String, headerFields: Map<String?, List<String>>?) {
        if (host.isEmpty() || headerFields.isNullOrEmpty()) return
        headerFields.forEach { (name, values) ->
            if (name != null && name.equals("Set-Cookie", ignoreCase = true)) {
                values.forEach { rawCookie -> storeCookie(host, rawCookie) }
            }
        }
    }

    private fun storeCookie(host: String, rawCookie: String) {
        val segments = rawCookie.split(';')
        val nameValue = segments.firstOrNull()?.trim() ?: return
        val eqIdx = nameValue.indexOf('=')
        if (eqIdx <= 0) return
        val cookieName = nameValue.substring(0, eqIdx).trim()
        val cookieValue = nameValue.substring(eqIdx + 1).trim()
        if (cookieName.isEmpty()) return

        var maxAgeZero = false
        var targetHost = host
        for (i in 1 until segments.size) {
            val attr = segments[i].trim()
            if (attr.startsWith("Max-Age=", ignoreCase = true)) {
                val maxAge = attr.substringAfter('=').trim().toLongOrNull()
                if (maxAge != null && maxAge <= 0L) maxAgeZero = true
            } else if (attr.startsWith("Domain=", ignoreCase = true)) {
                val domain = attr.substringAfter('=').trim().trimStart('.').lowercase(Locale.ROOT)
                if (domain.contains('.') && (host == domain || host.endsWith(".$domain"))) {
                    targetHost = domain
                }
            }
        }

        updateHostCookieMap(host, cookieName, cookieValue, maxAgeZero)
        if (targetHost != host) {
            updateHostCookieMap(targetHost, cookieName, cookieValue, maxAgeZero)
        }
    }

    private fun updateHostCookieMap(host: String, name: String, value: String, remove: Boolean) {
        val jar = hostCookies.computeIfAbsent(host) { ConcurrentHashMap() }
        if (remove) {
            jar.remove(name)
        } else {
            jar[name] = value
        }
    }

    private fun buildCookieHeader(host: String, explicitCookieHeader: String?): String? {
        val merged = LinkedHashMap<String, String>()
        if (!explicitCookieHeader.isNullOrBlank()) {
            explicitCookieHeader.split(';').forEach { part ->
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    merged[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
                }
            }
        }
        if (host.isNotEmpty()) {
            val dotIdx = host.indexOf('.')
            if (dotIdx > 0 && host.indexOf('.', dotIdx + 1) > 0) {
                val parentDomain = host.substring(dotIdx + 1)
                hostCookies[parentDomain]?.forEach { (k, v) -> merged[k] = v }
            }
            hostCookies[host]?.forEach { (k, v) -> merged[k] = v }
        }
        if (merged.isEmpty()) return null
        return merged.entries.joinToString("; ") { (k, v) -> "$k=$v" }
    }

    private fun findHeaderCaseInsensitive(
        headerFields: Map<String?, List<String>>?,
        target: String
    ): String? {
        if (headerFields.isNullOrEmpty()) return null
        headerFields.forEach { (name, values) ->
            if (name != null && name.equals(target, ignoreCase = true)) {
                return values.lastOrNull()
            }
        }
        return null
    }

    private fun closeQuietly(connection: HttpURLConnection) {
        runCatching { connection.inputStream?.close() }
        runCatching { connection.errorStream?.close() }
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/108 Mobile Safari/537.36"
    }
}
