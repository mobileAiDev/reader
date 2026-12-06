package com.ldp.reader.source

import com.tencent.mmkv.MMKV
import java.util.concurrent.ConcurrentHashMap

/**
 * Online health of novel search sources, fed by every search request outcome.
 *
 * It never changes the static seed tier; it only
 *  - opens a circuit after [FAILURE_THRESHOLD] consecutive failures/timeouts (moving the source to the
 *    probation lane for an exponentially growing window), and
 *  - provides an in-lane ordering penalty for slow / unreliable sources.
 *
 * Cancelled requests (new search, back, early stop) must not be recorded.
 */
internal enum class SourceSearchOutcome {
    SUCCESS,
    FAILURE,
    TIMEOUT
}

internal data class SourceSearchHealth(
    val ewmaLatencyMs: Double = 0.0,
    val ewmaSuccess: Double = 1.0,
    val consecutiveFailures: Int = 0,
    val circuitOpenUntilMs: Long = 0L,
    val circuitOpenCount: Int = 0,
    val samples: Int = 0
) {
    fun encode(): String = listOf(
        ewmaLatencyMs.toLong(),
        (ewmaSuccess * 1_000).toLong(),
        consecutiveFailures,
        circuitOpenUntilMs,
        circuitOpenCount,
        samples
    ).joinToString("|")

    companion object {
        fun decode(value: String?): SourceSearchHealth? {
            val parts = value?.split("|") ?: return null
            if (parts.size < 6) return null
            return runCatching {
                SourceSearchHealth(
                    ewmaLatencyMs = parts[0].toDouble(),
                    ewmaSuccess = parts[1].toDouble() / 1_000.0,
                    consecutiveFailures = parts[2].toInt(),
                    circuitOpenUntilMs = parts[3].toLong(),
                    circuitOpenCount = parts[4].toInt(),
                    samples = parts[5].toInt()
                )
            }.getOrNull()
        }
    }
}

internal interface SourceSearchHealthStorage {
    fun read(key: String): SourceSearchHealth?
    fun write(key: String, value: SourceSearchHealth)
    fun flush()
}

internal class InMemorySourceSearchHealthStorage : SourceSearchHealthStorage {
    private val values = ConcurrentHashMap<String, SourceSearchHealth>()
    override fun read(key: String): SourceSearchHealth? = values[key]
    override fun write(key: String, value: SourceSearchHealth) {
        values[key] = value
    }
    override fun flush() = Unit
}

internal class MmkvSourceSearchHealthStorage : SourceSearchHealthStorage {
    private val mmkv by lazy { MMKV.mmkvWithID(MMKV_ID) }
    override fun read(key: String): SourceSearchHealth? = SourceSearchHealth.decode(mmkv.decodeString(key, null))
    override fun write(key: String, value: SourceSearchHealth) {
        mmkv.encode(key, value.encode())
    }
    override fun flush() = Unit

    private companion object {
        const val MMKV_ID = "source_search_health_v1"
    }
}

internal class SourceSearchHealthTracker(
    private val storage: SourceSearchHealthStorage = defaultStorage(),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val cache = ConcurrentHashMap<String, SourceSearchHealth>()

    fun record(sourceKey: String, outcome: SourceSearchOutcome, durationMs: Long) {
        if (sourceKey.isBlank()) return
        val now = clock()
        val updated = synchronized(this) {
            val current = health(sourceKey)
            val success = outcome == SourceSearchOutcome.SUCCESS
            val latency = durationMs.coerceAtLeast(0L).toDouble()
            val next = if (success) {
                current.copy(
                    ewmaLatencyMs = ewma(current.ewmaLatencyMs, latency, current.samples),
                    ewmaSuccess = ewma(current.ewmaSuccess, 1.0, current.samples),
                    consecutiveFailures = 0,
                    circuitOpenUntilMs = 0L,
                    circuitOpenCount = 0,
                    samples = current.samples + 1
                )
            } else {
                val failures = current.consecutiveFailures + 1
                val opens = failures >= FAILURE_THRESHOLD && now >= current.circuitOpenUntilMs
                val openCount = if (opens) current.circuitOpenCount + 1 else current.circuitOpenCount
                current.copy(
                    ewmaLatencyMs = ewma(current.ewmaLatencyMs, latency, current.samples),
                    ewmaSuccess = ewma(current.ewmaSuccess, 0.0, current.samples),
                    consecutiveFailures = failures,
                    circuitOpenUntilMs = if (opens) now + circuitWindowMs(openCount) else current.circuitOpenUntilMs,
                    circuitOpenCount = openCount,
                    samples = current.samples + 1
                )
            }
            cache[sourceKey] = next
            next
        }
        storage.write(sourceKey, updated)
    }

    fun isCircuitOpen(sourceKey: String): Boolean {
        return health(sourceKey).circuitOpenUntilMs > clock()
    }

    fun orderingPenalty(sourceKey: String): Int {
        val health = health(sourceKey)
        val recentFailurePenalty = when {
            health.consecutiveFailures >= 2 -> REPEATED_FAILURE_PENALTY
            health.consecutiveFailures == 1 -> RECENT_FAILURE_PENALTY
            else -> 0
        }
        if (health.samples < MIN_SAMPLES_FOR_PENALTY) return recentFailurePenalty
        val latencyPenalty = when {
            health.ewmaLatencyMs > SLOW_LATENCY_MS -> SLOW_PENALTY
            health.ewmaLatencyMs > SLUGGISH_LATENCY_MS -> SLUGGISH_PENALTY
            else -> 0
        }
        val failurePenalty = if (health.ewmaSuccess < UNRELIABLE_SUCCESS) UNRELIABLE_PENALTY else 0
        return latencyPenalty + maxOf(failurePenalty, recentFailurePenalty)
    }

    fun snapshot(sourceKey: String): SourceSearchHealth = health(sourceKey)

    fun flush() {
        storage.flush()
    }

    private fun health(sourceKey: String): SourceSearchHealth {
        return cache.getOrPut(sourceKey) { storage.read(sourceKey) ?: SourceSearchHealth() }
    }

    private fun ewma(previous: Double, value: Double, samples: Int): Double {
        if (samples <= 0) return value
        return previous + EWMA_ALPHA * (value - previous)
    }

    private fun circuitWindowMs(openCount: Int): Long {
        val multiplier = 1L shl (openCount - 1).coerceIn(0, 10)
        return (BASE_CIRCUIT_WINDOW_MS * multiplier).coerceAtMost(MAX_CIRCUIT_WINDOW_MS)
    }

    companion object {
        const val FAILURE_THRESHOLD = 3
        const val EWMA_ALPHA = 0.3
        const val BASE_CIRCUIT_WINDOW_MS = 10 * 60_000L
        const val MAX_CIRCUIT_WINDOW_MS = 6 * 60 * 60_000L
        const val MIN_SAMPLES_FOR_PENALTY = 3
        const val SLOW_LATENCY_MS = 6_000.0
        const val SLUGGISH_LATENCY_MS = 3_000.0
        const val SLOW_PENALTY = 600
        const val SLUGGISH_PENALTY = 300
        const val UNRELIABLE_SUCCESS = 0.3
        const val UNRELIABLE_PENALTY = 800
        const val RECENT_FAILURE_PENALTY = 400
        const val REPEATED_FAILURE_PENALTY = 800

        private fun defaultStorage(): SourceSearchHealthStorage {
            return runCatching { MmkvSourceSearchHealthStorage().also { it.read("probe") } }
                .getOrElse { InMemorySourceSearchHealthStorage() }
        }
    }
}
