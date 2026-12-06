package com.ldp.reader.source

/**
 * Pure (clock-injected, coroutine-free) dispatch policy for the progressive novel search.
 *
 * Sources are grouped into priority lanes (0 = book personal tier, 1..3 = static quality tiers,
 * [SourceSearchDispatchConfig.PROBATION_LANE] = circuit-open sources that only get a few recovery probes).
 * Lanes are a priority queue, not barriers:
 *  - lane 0 and the first non-personal lane are unlocked at start, so the first full window is the
 *    prioritized head of the source list;
 *  - lane L+1 unlocks once lane L has been fully dispatched AND either enough of lane L completed
 *    ([SourceSearchDispatchConfig.unlockCompletionRatio]) or [SourceSearchDispatchConfig.unlockWaitMs]
 *    elapsed since lane L was fully dispatched;
 *  - unlocking never cancels in-flight work. Per-request hard timeouts are owned by the runner.
 *
 * Not thread-safe; callers synchronize.
 */
internal data class LaneSource(
    val index: Int,
    val lane: Int,
    val key: String
)

internal data class SourceSearchDispatchConfig(
    val maxConcurrency: Int,
    val unlockCompletionRatio: Double = DEFAULT_UNLOCK_COMPLETION_RATIO,
    val unlockWaitMs: (Int) -> Long,
    val maxProbationSources: Int = DEFAULT_MAX_PROBATION_SOURCES
) {
    companion object {
        const val PROBATION_LANE = 4
        const val DEFAULT_UNLOCK_COMPLETION_RATIO = 0.75
        const val DEFAULT_MAX_PROBATION_SOURCES = 8
    }
}

internal data class LaneUnlock(
    val lane: Int,
    val reason: String,
    val sources: Int
)

internal class SourceSearchDispatchState(
    sources: List<LaneSource>,
    private val config: SourceSearchDispatchConfig,
    startedAtMs: Long
) {
    private val lanes: List<Int>
    private val queues = LinkedHashMap<Int, ArrayDeque<LaneSource>>()
    private val laneTotals = HashMap<Int, Int>()
    private val laneCompleted = HashMap<Int, Int>()
    private val laneUnlockedAtMs = HashMap<Int, Long>()
    private val laneDrainedAtMs = HashMap<Int, Long>()
    private val laneByKey = HashMap<String, Int>()
    private val completedKeys = HashSet<String>()
    private val pendingUnlocks = ArrayList<LaneUnlock>()
    private val pendingSettled = ArrayList<Int>()
    private val settledLanes = LinkedHashSet<Int>()
    private var dispatchedCount = 0

    init {
        val seenKeys = HashSet<String>()
        val byLane = sources
            .filter { source -> seenKeys.add(source.key) }
            .groupBy { source -> source.lane }
            .toSortedMap()
        byLane.forEach { (lane, laneSources) ->
            val accepted = if (lane == SourceSearchDispatchConfig.PROBATION_LANE) {
                laneSources.take(config.maxProbationSources.coerceAtLeast(0))
            } else {
                laneSources
            }
            if (accepted.isEmpty()) return@forEach
            queues[lane] = ArrayDeque(accepted)
            laneTotals[lane] = accepted.size
            laneCompleted[lane] = 0
        }
        lanes = queues.keys.sorted()
        // The personal lane (0) never gates the first static lane: both start together so the first
        // full window is the prioritized head of the source list.
        lanes.firstOrNull { lane -> lane > 0 }?.let { firstStaticLane ->
            lanes.filter { lane -> lane <= firstStaticLane }.forEach { lane ->
                unlock(lane, "initial", startedAtMs)
            }
        } ?: lanes.forEach { lane -> unlock(lane, "initial", startedAtMs) }
    }

    val totalSources: Int get() = laneTotals.values.sum()

    fun laneOf(key: String): Int? = laneByKey[key]

    fun unlockedLanes(): Set<Int> = laneUnlockedAtMs.keys.toSortedSet()

    fun isUnlocked(lane: Int): Boolean = lane in laneUnlockedAtMs

    /** Sources to dispatch now, at most the free slots, in lane-priority then input order. */
    fun nextToDispatch(nowMs: Long, inFlight: Int): List<LaneSource> {
        refreshUnlocks(nowMs)
        var free = (config.maxConcurrency - inFlight).coerceAtLeast(0)
        if (free == 0) return emptyList()
        val output = ArrayList<LaneSource>(free)
        for (lane in lanes) {
            if (free == 0) break
            if (lane !in laneUnlockedAtMs) break
            val queue = queues.getValue(lane)
            while (free > 0 && queue.isNotEmpty()) {
                val source = queue.removeFirst()
                laneByKey[source.key] = lane
                output.add(source)
                dispatchedCount += 1
                free -= 1
            }
            if (queue.isEmpty() && lane !in laneDrainedAtMs) {
                laneDrainedAtMs[lane] = nowMs
            }
        }
        refreshUnlocks(nowMs)
        return output
    }

    fun onCompleted(key: String, nowMs: Long) {
        val lane = laneByKey[key] ?: return
        if (!completedKeys.add(key)) return
        val completed = (laneCompleted[lane] ?: 0) + 1
        laneCompleted[lane] = completed
        if (completed >= (laneTotals[lane] ?: 0) && settledLanes.add(lane)) {
            pendingSettled.add(lane)
        }
        refreshUnlocks(nowMs)
    }

    fun drainNewlyUnlocked(): List<LaneUnlock> {
        val output = pendingUnlocks.toList()
        pendingUnlocks.clear()
        return output
    }

    fun drainNewlySettled(): List<Int> {
        val output = pendingSettled.toList()
        pendingSettled.clear()
        return output
    }

    fun settledLanes(): Set<Int> = settledLanes.toSet()

    /** No source is waiting in any queue (locked lanes included). */
    fun isExhausted(): Boolean = queues.values.all { queue -> queue.isEmpty() }

    /** Every accepted source was dispatched and completed. */
    fun isAllCompleted(): Boolean = isExhausted() && completedKeys.size >= dispatchedCount

    fun completedCount(): Int = completedKeys.size

    fun dispatchedCount(): Int = dispatchedCount

    /** Earliest wall-clock time at which a locked lane can unlock purely by waiting, or null. */
    fun nextTimedUnlockAtMs(): Long? {
        val nextLocked = nextLockedLane() ?: return null
        val previous = previousLane(nextLocked) ?: return null
        val drainedAt = laneDrainedAtMs[previous] ?: return null
        return drainedAt + config.unlockWaitMs(previous).coerceAtLeast(0L)
    }

    private fun refreshUnlocks(nowMs: Long) {
        while (true) {
            val nextLocked = nextLockedLane() ?: return
            val previous = previousLane(nextLocked) ?: return
            if (previous !in laneUnlockedAtMs) return
            if (queues.getValue(previous).isNotEmpty()) return
            val drainedAt = laneDrainedAtMs[previous] ?: return
            val total = laneTotals[previous] ?: 0
            val completed = laneCompleted[previous] ?: 0
            val ratio = if (total <= 0) 1.0 else completed.toDouble() / total
            val reason = when {
                ratio >= config.unlockCompletionRatio -> "ratio"
                nowMs - drainedAt >= config.unlockWaitMs(previous) -> "wait"
                else -> return
            }
            unlock(nextLocked, reason, nowMs)
        }
    }

    private fun unlock(lane: Int, reason: String, nowMs: Long) {
        if (lane in laneUnlockedAtMs) return
        laneUnlockedAtMs[lane] = nowMs
        pendingUnlocks.add(LaneUnlock(lane, reason, laneTotals[lane] ?: 0))
    }

    private fun nextLockedLane(): Int? = lanes.firstOrNull { lane -> lane !in laneUnlockedAtMs }

    private fun previousLane(lane: Int): Int? = lanes.lastOrNull { candidate -> candidate < lane }
}
