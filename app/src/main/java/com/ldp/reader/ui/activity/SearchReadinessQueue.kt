package com.ldp.reader.ui.activity

import com.ldp.reader.source.SourceContentTierPrepareResult

/**
 * Post-search reading-source preparation queue (pure, clock-injected, not thread-safe).
 *
 * Replaces the old "prepare the first 32 books one by one, restart from the first book on any retry"
 * loop. Priorities: a clicked book first, then the top visible books, then other visible books, and
 * off-screen books only when nothing else is waiting. A retry only backs off that single book.
 */
internal enum class ReadinessPriority {
    CLICKED,
    VISIBLE_TOP,
    VISIBLE,
    OFFSCREEN
}

internal enum class ReadinessState {
    PENDING,
    RUNNING,
    BACKOFF,
    READY,
    EXHAUSTED
}

internal class SearchReadinessQueue(
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    private val topVisibleCount: Int = DEFAULT_TOP_VISIBLE_COUNT,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS
) {
    private class Entry(
        val key: String,
        var position: Int,
        var state: ReadinessState = ReadinessState.PENDING,
        var attempts: Int = 0,
        var retryAtMs: Long = 0L,
        var clicked: Boolean = false
    )

    private val entries = LinkedHashMap<String, Entry>()
    private var visibleFirst = 0
    private var visibleLast = topVisibleCount - 1

    /** New result list (display order). Known keys keep their state; vanished keys are dropped unless running. */
    fun submitResults(keys: List<String>) {
        val distinctKeys = keys.filter { it.isNotBlank() }.distinct()
        val keySet = distinctKeys.toHashSet()
        entries.entries.removeIf { (key, entry) ->
            key !in keySet && entry.state != ReadinessState.RUNNING
        }
        distinctKeys.forEachIndexed { index, key ->
            val entry = entries.getOrPut(key) { Entry(key, index) }
            entry.position = index
        }
    }

    /** Already-ready books (e.g. validated during search) never need preparation. */
    fun markReady(key: String) {
        entries[key]?.state = ReadinessState.READY
    }

    fun onVisibleRange(first: Int, last: Int) {
        if (first < 0 || last < first) return
        visibleFirst = first
        visibleLast = last
    }

    fun onClicked(key: String) {
        val entry = entries[key] ?: return
        entry.clicked = true
        if (entry.state == ReadinessState.BACKOFF) {
            entry.state = ReadinessState.PENDING
            entry.retryAtMs = 0L
        }
        if (entry.state == ReadinessState.EXHAUSTED) {
            // A user click deserves one more explicit attempt.
            entry.state = ReadinessState.PENDING
            entry.attempts = (maxAttempts - 1).coerceAtLeast(0)
        }
    }

    fun priorityOf(key: String): ReadinessPriority? {
        val entry = entries[key] ?: return null
        return priority(entry)
    }

    fun stateOf(key: String): ReadinessState? = entries[key]?.state

    /** Keys to start now (at most the free slots), best priority first, then display order. */
    fun next(nowMs: Long): List<String> {
        val running = entries.values.count { it.state == ReadinessState.RUNNING }
        var free = (maxConcurrency - running).coerceAtLeast(0)
        if (free == 0) return emptyList()
        val ready = entries.values
            .filter { entry -> entry.state == ReadinessState.PENDING || (entry.state == ReadinessState.BACKOFF && entry.retryAtMs <= nowMs) }
            .sortedWith(compareBy<Entry> { priority(it).ordinal }.thenBy { it.position })
        val hasNonOffscreen = ready.any { priority(it) != ReadinessPriority.OFFSCREEN }
        val output = ArrayList<String>()
        for (entry in ready) {
            if (free == 0) break
            if (priority(entry) == ReadinessPriority.OFFSCREEN && hasNonOffscreen) break
            entry.state = ReadinessState.RUNNING
            entry.attempts += 1
            output.add(entry.key)
            free -= 1
        }
        return output
    }

    fun onResult(key: String, result: SourceContentTierPrepareResult, nowMs: Long) {
        val entry = entries[key] ?: return
        when (result) {
            SourceContentTierPrepareResult.READY -> entry.state = ReadinessState.READY
            SourceContentTierPrepareResult.EXHAUSTED -> entry.state = ReadinessState.EXHAUSTED
            SourceContentTierPrepareResult.RETRY_LATER -> {
                if (entry.attempts >= maxAttempts) {
                    entry.state = ReadinessState.EXHAUSTED
                } else {
                    entry.state = ReadinessState.BACKOFF
                    entry.retryAtMs = nowMs + backoffMs(entry.attempts)
                }
            }
        }
    }

    /** A cancelled run (search replaced, screen left) goes back to pending without consuming an attempt. */
    fun onCancelled(key: String) {
        val entry = entries[key] ?: return
        if (entry.state == ReadinessState.RUNNING) {
            entry.state = ReadinessState.PENDING
            entry.attempts = (entry.attempts - 1).coerceAtLeast(0)
        }
    }

    fun nextRetryAtMs(): Long? = entries.values
        .filter { it.state == ReadinessState.BACKOFF }
        .minOfOrNull { it.retryAtMs }

    fun isIdle(): Boolean = entries.values.none { entry ->
        entry.state == ReadinessState.PENDING ||
            entry.state == ReadinessState.RUNNING ||
            entry.state == ReadinessState.BACKOFF
    }

    fun terminalCount(): Int = entries.values.count { entry ->
        entry.state == ReadinessState.READY || entry.state == ReadinessState.EXHAUSTED
    }

    fun runningCount(): Int = entries.values.count { it.state == ReadinessState.RUNNING }

    fun readyCount(): Int = entries.values.count { it.state == ReadinessState.READY }

    fun size(): Int = entries.size

    fun maxAttemptsSeen(): Int = entries.values.maxOfOrNull { it.attempts } ?: 0

    fun hasPendingWork(includeOffscreen: Boolean): Boolean = entries.values.any { entry ->
        (entry.state == ReadinessState.PENDING || entry.state == ReadinessState.BACKOFF || entry.state == ReadinessState.RUNNING) &&
            (includeOffscreen || priority(entry) != ReadinessPriority.OFFSCREEN)
    }

    fun hasClickedWork(): Boolean = entries.values.any { entry ->
        entry.clicked &&
            (entry.state == ReadinessState.PENDING || entry.state == ReadinessState.BACKOFF || entry.state == ReadinessState.RUNNING)
    }

    private fun priority(entry: Entry): ReadinessPriority {
        if (entry.clicked) return ReadinessPriority.CLICKED
        val position = entry.position
        if (position < visibleFirst || position > visibleLast) return ReadinessPriority.OFFSCREEN
        return if (position - visibleFirst < topVisibleCount) ReadinessPriority.VISIBLE_TOP else ReadinessPriority.VISIBLE
    }

    private fun backoffMs(attempts: Int): Long {
        val multiplier = 1L shl (attempts - 1).coerceIn(0, 10)
        return (initialBackoffMs * multiplier).coerceAtMost(maxBackoffMs)
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENCY = 2
        const val DEFAULT_TOP_VISIBLE_COUNT = 3
        const val DEFAULT_MAX_ATTEMPTS = 4
        const val DEFAULT_INITIAL_BACKOFF_MS = 2_000L
        const val DEFAULT_MAX_BACKOFF_MS = 30_000L
    }
}
