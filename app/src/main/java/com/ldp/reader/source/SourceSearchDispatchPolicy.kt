package com.ldp.reader.source

/**
 * Pure (clock-injected, coroutine-free) dispatch policy for the progressive novel search.
 *
 * Sources are grouped into priority lanes (0 = book personal tier, 1..3 = static quality tiers,
 * [SourceSearchDispatchConfig.PROBATION_LANE] = circuit-open sources that only get a few recovery probes).
 * Lanes are a priority queue, not barriers:
 *  - lane 0 and the first static lane are unlocked at start, so the first full window is the
 *    prioritized head of the source list;
 *  - personal lane (0) drains first; static lanes (1..3) unlock when the previous lane hits both
 *    queue exhaustion + [SourceSearchDispatchConfig.unlockCompletionRatio], OR when
 *    [SourceSearchDispatchConfig.unlockWaitMs] has elapsed since the previous lane unlocked;
 *  - unlocked static lanes interleave round-robin starting with any newly time-unlocked lane so a
 *    large stalled lane cannot starve later tiers;
 *  - [SourceSearchDispatchConfig.PROBATION_LANE] unlocks and dispatches only after every non-probation
 *    lane queue has drained;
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
    private val staticLanes: List<Int>
    private var nextStaticLanePos: Int = 0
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
        staticLanes = lanes.filter { lane -> lane in 1 until SourceSearchDispatchConfig.PROBATION_LANE }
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

    /** Sources to dispatch now, at most the free slots: personal lane first, static lanes round-robin, probation last. */
    fun nextToDispatch(nowMs: Long, inFlight: Int): List<LaneSource> {
        refreshUnlocks(nowMs)
        var free = (config.maxConcurrency - inFlight).coerceAtLeast(0)
        if (free == 0) return emptyList()
        val output = ArrayList<LaneSource>(free)
        queues[0]?.let { personalQueue ->
            if (0 in laneUnlockedAtMs) {
                while (free > 0 && personalQueue.isNotEmpty()) {
                    val source = personalQueue.removeFirst()
                    laneByKey[source.key] = 0
                    output.add(source)
                    dispatchedCount += 1
                    free -= 1
                }
                if (personalQueue.isEmpty() && 0 !in laneDrainedAtMs) {
                    laneDrainedAtMs[0] = nowMs
                }
            }
        }
        if (free > 0 && staticLanes.isNotEmpty()) {
            var scanned = 0
            while (free > 0 && scanned < staticLanes.size) {
                val idx = nextStaticLanePos % staticLanes.size
                nextStaticLanePos = (idx + 1) % staticLanes.size
                val lane = staticLanes[idx]
                if (lane in laneUnlockedAtMs) {
                    val queue = queues.getValue(lane)
                    if (queue.isNotEmpty()) {
                        val source = queue.removeFirst()
                        laneByKey[source.key] = lane
                        output.add(source)
                        dispatchedCount += 1
                        free -= 1
                        if (queue.isEmpty() && lane !in laneDrainedAtMs) {
                            laneDrainedAtMs[lane] = nowMs
                        }
                        scanned = 0
                        continue
                    }
                }
                scanned += 1
            }
        }
        if (free > 0 &&
            SourceSearchDispatchConfig.PROBATION_LANE in laneUnlockedAtMs &&
            allNonProbationQueuesEmpty()
        ) {
            val probationQueue = queues.getValue(SourceSearchDispatchConfig.PROBATION_LANE)
            while (free > 0 && probationQueue.isNotEmpty()) {
                val source = probationQueue.removeFirst()
                laneByKey[source.key] = SourceSearchDispatchConfig.PROBATION_LANE
                output.add(source)
                dispatchedCount += 1
                free -= 1
            }
            if (probationQueue.isEmpty() && SourceSearchDispatchConfig.PROBATION_LANE !in laneDrainedAtMs) {
                laneDrainedAtMs[SourceSearchDispatchConfig.PROBATION_LANE] = nowMs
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
        if (previous !in laneUnlockedAtMs) return null
        val anchorMs = if (nextLocked == SourceSearchDispatchConfig.PROBATION_LANE) {
            if (!allNonProbationQueuesEmpty()) return null
            latestNonProbationDrainedAtMs()
        } else {
            laneUnlockedAtMs[previous]
        } ?: return null
        return anchorMs + config.unlockWaitMs(previous).coerceAtLeast(0L)
    }

    private fun refreshUnlocks(nowMs: Long) {
        while (true) {
            val nextLocked = nextLockedLane() ?: return
            val previous = previousLane(nextLocked) ?: return
            if (previous !in laneUnlockedAtMs) return
            val total = laneTotals[previous] ?: 0
            val completed = laneCompleted[previous] ?: 0
            val ratio = if (total <= 0) 1.0 else completed.toDouble() / total
            val reason = if (nextLocked == SourceSearchDispatchConfig.PROBATION_LANE) {
                if (!allNonProbationQueuesEmpty()) return
                val drainedAt = latestNonProbationDrainedAtMs() ?: return
                val allPreviousDoneRatioMet = lanes
                    .filter { lane -> lane < SourceSearchDispatchConfig.PROBATION_LANE }
                    .all { lane ->
                        val t = laneTotals[lane] ?: 0
                        val c = laneCompleted[lane] ?: 0
                        t <= 0 || c.toDouble() / t >= config.unlockCompletionRatio
                    }
                when {
                    allPreviousDoneRatioMet -> "ratio"
                    nowMs - drainedAt >= config.unlockWaitMs(previous) -> "wait"
                    else -> return
                }
            } else {
                val unlockedAt = laneUnlockedAtMs[previous] ?: return
                val previousQueue = queues.getValue(previous)
                val previousEmpty = previousQueue.isEmpty()
                val previousStarted = previousEmpty || previousQueue.size < total
                when {
                    previousEmpty && ratio >= config.unlockCompletionRatio -> "ratio"
                    previousStarted && nowMs - unlockedAt >= config.unlockWaitMs(previous) -> "wait"
                    else -> return
                }
            }
            unlock(nextLocked, reason, nowMs)
        }
    }

    private fun allNonProbationQueuesEmpty(): Boolean =
        lanes.all { lane -> lane >= SourceSearchDispatchConfig.PROBATION_LANE || queues.getValue(lane).isEmpty() }

    private fun latestNonProbationDrainedAtMs(): Long? =
        lanes.filter { lane -> lane < SourceSearchDispatchConfig.PROBATION_LANE }
            .mapNotNull { lane -> laneDrainedAtMs[lane] }
            .maxOrNull()

    private fun unlock(lane: Int, reason: String, nowMs: Long) {
        if (lane in laneUnlockedAtMs) return
        laneUnlockedAtMs[lane] = nowMs
        if (reason == "wait" && lane in 1 until SourceSearchDispatchConfig.PROBATION_LANE) {
            val pos = staticLanes.indexOf(lane)
            if (pos >= 0) nextStaticLanePos = pos
        }
        pendingUnlocks.add(LaneUnlock(lane, reason, laneTotals[lane] ?: 0))
    }

    private fun nextLockedLane(): Int? = lanes.firstOrNull { lane -> lane !in laneUnlockedAtMs }

    private fun previousLane(lane: Int): Int? = lanes.lastOrNull { candidate -> candidate < lane }
}
