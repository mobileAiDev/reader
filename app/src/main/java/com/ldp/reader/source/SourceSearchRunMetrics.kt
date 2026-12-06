package com.ldp.reader.source

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Per-search metrics emitted once as `source_search_summary` so search changes can be compared
 * against a baseline (time to first result, time to first readable result, request volume, stop reason).
 */
internal class SourceSearchRunMetrics(
    val startedAtMs: Long = System.currentTimeMillis()
) {
    private val firstPublishAtMs = AtomicLong(0L)
    private val firstReadableAtMs = AtomicLong(0L)
    val timedOutRequests = AtomicInteger()
    val lanesUnlocked = AtomicInteger()
    private val stopReason = AtomicReference("completed")
    private val inFlightAtStop = AtomicInteger(-1)

    fun onPublished(resultCount: Int, readableCount: Int, nowMs: Long = System.currentTimeMillis()) {
        if (resultCount > 0) firstPublishAtMs.compareAndSet(0L, nowMs)
        if (readableCount > 0) firstReadableAtMs.compareAndSet(0L, nowMs)
    }

    fun stop(reason: String, inFlight: Int) {
        stopReason.set(reason)
        inFlightAtStop.compareAndSet(-1, inFlight)
    }

    fun markReason(reason: String) {
        stopReason.set(reason)
    }

    fun firstPublishMs(): Long = firstPublishAtMs.get().takeIf { it > 0L }?.minus(startedAtMs) ?: -1L

    fun firstReadableMs(): Long = firstReadableAtMs.get().takeIf { it > 0L }?.minus(startedAtMs) ?: -1L

    fun stopReason(): String = stopReason.get()

    fun summaryFields(
        progressive: Boolean,
        sources: Int,
        started: Int,
        completed: Int,
        success: Int,
        rawCandidates: Int,
        output: Int,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        return AiBridgeTrace.fields(
            "progressive" to progressive,
            "firstPublishMs" to firstPublishMs(),
            "firstReadableMs" to firstReadableMs(),
            "durationMs" to (nowMs - startedAtMs),
            "sources" to sources,
            "started" to started,
            "completed" to completed,
            "success" to success,
            "timeouts" to timedOutRequests.get(),
            "lanesUnlocked" to lanesUnlocked.get(),
            "stopReason" to stopReason.get(),
            "inFlightAtStop" to inFlightAtStop.get().coerceAtLeast(0),
            "rawCandidates" to rawCandidates,
            "output" to output
        )
    }
}
