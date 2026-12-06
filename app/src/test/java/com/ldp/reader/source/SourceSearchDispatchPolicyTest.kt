package com.ldp.reader.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSearchDispatchPolicyTest {
    private fun sources(lane: Int, count: Int, offset: Int = 0): List<LaneSource> =
        (0 until count).map { index -> LaneSource(offset + index, lane, "L$lane-$index") }

    private fun state(
        sources: List<LaneSource>,
        maxConcurrency: Int = 16,
        unlockWaitMs: Long = 4_000L,
        maxProbation: Int = 8
    ) = SourceSearchDispatchState(
        sources = sources,
        config = SourceSearchDispatchConfig(
            maxConcurrency = maxConcurrency,
            unlockWaitMs = { unlockWaitMs },
            maxProbationSources = maxProbation
        ),
        startedAtMs = 0L
    )

    @Test
    fun firstWindowIsThePrioritizedHeadAcrossPersonalAndFirstStaticLane() {
        val all = sources(0, 2) + sources(1, 20, offset = 2) + sources(2, 10, offset = 22)
        val dispatch = state(all)

        val first = dispatch.nextToDispatch(nowMs = 0L, inFlight = 0)

        assertEquals(16, first.size)
        assertEquals(all.take(16).map { it.key }, first.map { it.key })
        assertEquals(setOf(0, 1), dispatch.unlockedLanes())
    }

    @Test
    fun neverDispatchesMoreThanTheFreeSlots() {
        val dispatch = state(sources(1, 40))
        val first = dispatch.nextToDispatch(0L, inFlight = 0)
        assertEquals(16, first.size)
        assertTrue(dispatch.nextToDispatch(1L, inFlight = 16).isEmpty())
        dispatch.onCompleted(first[0].key, 2L)
        dispatch.onCompleted(first[1].key, 2L)
        assertEquals(2, dispatch.nextToDispatch(3L, inFlight = 14).size)
    }

    @Test
    fun aSingleSlowSourceDoesNotHoldBackTheNextLaneOnceMostOfTheLaneCompleted() {
        val laneOne = sources(1, 8)
        val laneTwo = sources(2, 4, offset = 8)
        val dispatch = state(laneOne + laneTwo, unlockWaitMs = 60_000L)

        val first = dispatch.nextToDispatch(0L, inFlight = 0)
        assertEquals(laneOne.map { it.key }, first.map { it.key })
        assertFalse(dispatch.isUnlocked(2))
        // 6 of 8 completed (75%), 2 still in flight (one of them very slow).
        first.take(6).forEach { dispatch.onCompleted(it.key, 500L) }

        val next = dispatch.nextToDispatch(500L, inFlight = 2)

        assertTrue(dispatch.isUnlocked(2))
        assertEquals(laneTwo.map { it.key }, next.map { it.key })
        assertEquals(listOf(LaneUnlock(1, "initial", 8), LaneUnlock(2, "ratio", 4)), dispatch.drainNewlyUnlocked())
    }

    @Test
    fun theNextLaneUnlocksAfterTheWaitEvenWhenTheLaneIsMostlyStillRunning() {
        val dispatch = state(sources(1, 4) + sources(2, 4, offset = 4), unlockWaitMs = 4_000L)
        dispatch.nextToDispatch(0L, inFlight = 0)

        assertTrue(dispatch.nextToDispatch(3_999L, inFlight = 4).isEmpty())
        assertFalse(dispatch.isUnlocked(2))
        assertEquals(4_000L, dispatch.nextTimedUnlockAtMs())

        val next = dispatch.nextToDispatch(4_000L, inFlight = 4)

        assertTrue(dispatch.isUnlocked(2))
        assertEquals(4, next.size)
    }

    @Test
    fun aLaneThatIsNotFullyDispatchedKeepsPriorityOverLaterLanes() {
        val dispatch = state(sources(1, 20) + sources(2, 4, offset = 20), unlockWaitMs = 0L)
        val first = dispatch.nextToDispatch(0L, inFlight = 0)
        first.forEach { dispatch.onCompleted(it.key, 10L) }

        val second = dispatch.nextToDispatch(10_000L, inFlight = 0)

        // Lane 1 still had 4 queued sources; they go first, then lane 2 (unlocked by ratio once drained).
        assertEquals((16 until 20).map { "L1-$it" }, second.take(4).map { it.key })
    }

    @Test
    fun personalLaneDoesNotGateTheFirstStaticLane() {
        val dispatch = state(sources(0, 1) + sources(2, 20, offset = 1))
        val first = dispatch.nextToDispatch(0L, inFlight = 0)
        assertEquals(16, first.size)
        assertEquals(setOf(0, 2), dispatch.unlockedLanes())
    }

    @Test
    fun probationLaneIsCappedAndComesLast() {
        val dispatch = state(sources(1, 2) + sources(SourceSearchDispatchConfig.PROBATION_LANE, 20, offset = 2), maxProbation = 3, unlockWaitMs = 0L)
        val first = dispatch.nextToDispatch(0L, inFlight = 0)
        assertEquals(listOf("L1-0", "L1-1"), first.map { it.key })
        val second = dispatch.nextToDispatch(1L, inFlight = 2)
        assertEquals(3, second.size)
        assertEquals(5, dispatch.totalSources)
        assertTrue(dispatch.isExhausted())
    }

    @Test
    fun settledLanesAreReportedOnceWhenEveryDispatchedSourceCompleted() {
        val dispatch = state(sources(1, 2) + sources(2, 1, offset = 2), unlockWaitMs = 0L)
        val first = dispatch.nextToDispatch(0L, inFlight = 0)
        dispatch.onCompleted(first[0].key, 1L)
        assertTrue(dispatch.drainNewlySettled().isEmpty())
        dispatch.onCompleted(first[1].key, 2L)
        assertEquals(listOf(1), dispatch.drainNewlySettled())
        assertTrue(dispatch.drainNewlySettled().isEmpty())
        val second = dispatch.nextToDispatch(3L, inFlight = 0)
        dispatch.onCompleted(second.single().key, 4L)
        assertEquals(listOf(2), dispatch.drainNewlySettled())
        assertTrue(dispatch.isAllCompleted())
    }
}
