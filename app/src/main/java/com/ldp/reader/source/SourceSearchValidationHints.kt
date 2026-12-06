package com.ldp.reader.source

import com.tencent.mmkv.MMKV
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent, lightweight search-validation hints keyed by source+book.
 *
 * The full validated candidate (with its in-memory catalog) cannot be persisted, so hints are only used to
 *  - skip re-validating candidates that recently failed deterministically (negative hint, short TTL), and
 *  - prioritize recently-good candidates inside a title group (positive hint, longer TTL).
 * A positive hint never skips the real validation: readingReady still requires a live validated catalog.
 */
internal data class SourceSearchValidationHint(
    val validation: String,
    val chapterCount: Int,
    val recordedAtMs: Long
) {
    fun encode(): String = listOf(validation.replace("|", "_"), chapterCount, recordedAtMs).joinToString("|")

    companion object {
        fun decode(value: String?): SourceSearchValidationHint? {
            val parts = value?.split("|") ?: return null
            if (parts.size < 3) return null
            return runCatching {
                SourceSearchValidationHint(parts[0], parts[1].toInt(), parts[2].toLong())
            }.getOrNull()
        }
    }
}

internal interface SourceSearchValidationHintStorage {
    fun read(key: String): SourceSearchValidationHint?
    fun write(key: String, value: SourceSearchValidationHint)
    fun remove(key: String)
}

internal class InMemorySourceSearchValidationHintStorage : SourceSearchValidationHintStorage {
    private val values = ConcurrentHashMap<String, SourceSearchValidationHint>()
    override fun read(key: String): SourceSearchValidationHint? = values[key]
    override fun write(key: String, value: SourceSearchValidationHint) {
        values[key] = value
    }
    override fun remove(key: String) {
        values.remove(key)
    }
}

internal class MmkvSourceSearchValidationHintStorage : SourceSearchValidationHintStorage {
    private val mmkv by lazy { MMKV.mmkvWithID(MMKV_ID) }
    override fun read(key: String): SourceSearchValidationHint? =
        SourceSearchValidationHint.decode(mmkv.decodeString(key, null))
    override fun write(key: String, value: SourceSearchValidationHint) {
        mmkv.encode(key, value.encode())
    }
    override fun remove(key: String) {
        mmkv.removeValueForKey(key)
    }

    private companion object {
        const val MMKV_ID = "source_search_validation_hints_v1"
    }
}

internal class SourceSearchValidationHints(
    private val storage: SourceSearchValidationHintStorage = defaultStorage(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val positiveTtlMs: Long = POSITIVE_TTL_MS
) {
    fun recordNegative(key: String, validation: String) {
        if (key.isBlank() || validation !in NEGATIVE_VALIDATIONS) return
        storage.write(key, SourceSearchValidationHint(validation, 0, clock()))
    }

    fun recordPositive(key: String, validation: String, chapterCount: Int) {
        if (key.isBlank()) return
        storage.write(key, SourceSearchValidationHint(POSITIVE_PREFIX + validation, chapterCount, clock()))
    }

    /** Recent failure validation label, or null when there is no fresh negative hint. */
    fun freshNegative(key: String): String? {
        val hint = storage.read(key) ?: return null
        if (hint.validation.startsWith(POSITIVE_PREFIX)) return null
        if (hint.validation !in NEGATIVE_VALIDATIONS) return null
        if (clock() - hint.recordedAtMs > negativeTtlMs(hint.validation)) {
            storage.remove(key)
            return null
        }
        return hint.validation
    }

    fun hasFreshPositive(key: String): Boolean {
        val hint = storage.read(key) ?: return false
        if (!hint.validation.startsWith(POSITIVE_PREFIX)) return false
        return clock() - hint.recordedAtMs <= positiveTtlMs
    }

    private fun negativeTtlMs(validation: String): Long {
        // A failed detail request can be a transient network error; a title mismatch is a stable fact.
        return if (validation == "detail-failed") TRANSIENT_NEGATIVE_TTL_MS else NEGATIVE_TTL_MS
    }

    companion object {
        const val NEGATIVE_TTL_MS = 30 * 60_000L
        const val TRANSIENT_NEGATIVE_TTL_MS = 5 * 60_000L
        const val POSITIVE_TTL_MS = 6 * 60 * 60_000L
        private const val POSITIVE_PREFIX = "ok:"
        val NEGATIVE_VALIDATIONS = setOf(
            "detail-failed",
            "detail-title-mismatch"
        )

        private fun defaultStorage(): SourceSearchValidationHintStorage {
            return runCatching { MmkvSourceSearchValidationHintStorage().also { it.read("probe") } }
                .getOrElse { InMemorySourceSearchValidationHintStorage() }
        }
    }
}
