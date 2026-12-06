package com.ldp.reader.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSearchHealthTrackerTest {
    private var now = 1_000_000L
    private fun tracker(storage: SourceSearchHealthStorage = InMemorySourceSearchHealthStorage()) =
        SourceSearchHealthTracker(storage = storage, clock = { now })

    @Test
    fun threeConsecutiveFailuresOrTimeoutsOpenTheCircuit() {
        val health = tracker()
        health.record("src", SourceSearchOutcome.TIMEOUT, 15_000)
        health.record("src", SourceSearchOutcome.FAILURE, 800)
        assertFalse(health.isCircuitOpen("src"))
        health.record("src", SourceSearchOutcome.TIMEOUT, 15_000)
        assertTrue(health.isCircuitOpen("src"))
        now += SourceSearchHealthTracker.BASE_CIRCUIT_WINDOW_MS + 1
        assertFalse(health.isCircuitOpen("src"))
    }

    @Test
    fun repeatedOpeningsGrowTheWindowUpToTheCap() {
        val health = tracker()
        repeat(3) { health.record("src", SourceSearchOutcome.FAILURE, 100) }
        val firstUntil = health.snapshot("src").circuitOpenUntilMs
        assertEquals(now + SourceSearchHealthTracker.BASE_CIRCUIT_WINDOW_MS, firstUntil)
        now = firstUntil + 1
        health.record("src", SourceSearchOutcome.FAILURE, 100)
        assertEquals(now + 2 * SourceSearchHealthTracker.BASE_CIRCUIT_WINDOW_MS, health.snapshot("src").circuitOpenUntilMs)
        repeat(20) {
            now = health.snapshot("src").circuitOpenUntilMs + 1
            health.record("src", SourceSearchOutcome.FAILURE, 100)
        }
        assertTrue(health.snapshot("src").circuitOpenUntilMs - now <= SourceSearchHealthTracker.MAX_CIRCUIT_WINDOW_MS)
    }

    @Test
    fun oneSuccessClosesTheCircuitAndResetsFailures() {
        val health = tracker()
        repeat(3) { health.record("src", SourceSearchOutcome.TIMEOUT, 15_000) }
        assertTrue(health.isCircuitOpen("src"))
        health.record("src", SourceSearchOutcome.SUCCESS, 900)
        assertFalse(health.isCircuitOpen("src"))
        assertEquals(0, health.snapshot("src").consecutiveFailures)
        assertEquals(0, health.snapshot("src").circuitOpenCount)
    }

    @Test
    fun slowAndUnreliableSourcesGetAnOrderingPenaltyOnlyWithEnoughSamples() {
        val health = tracker()
        health.record("slow", SourceSearchOutcome.SUCCESS, 9_000)
        health.record("slow", SourceSearchOutcome.SUCCESS, 9_000)
        assertEquals(0, health.orderingPenalty("slow"))
        health.record("slow", SourceSearchOutcome.SUCCESS, 9_000)
        assertEquals(SourceSearchHealthTracker.SLOW_PENALTY, health.orderingPenalty("slow"))

        repeat(2) { health.record("flaky", SourceSearchOutcome.SUCCESS, 400) }
        health.record("flaky", SourceSearchOutcome.FAILURE, 400)
        health.record("flaky", SourceSearchOutcome.FAILURE, 400)
        health.record("flaky", SourceSearchOutcome.FAILURE, 400)
        health.record("flaky", SourceSearchOutcome.SUCCESS, 400)
        health.record("flaky", SourceSearchOutcome.FAILURE, 400)
        health.record("flaky", SourceSearchOutcome.FAILURE, 400)
        assertTrue(health.snapshot("flaky").ewmaSuccess < SourceSearchHealthTracker.UNRELIABLE_SUCCESS)
        assertTrue(health.orderingPenalty("flaky") >= SourceSearchHealthTracker.UNRELIABLE_PENALTY)
        assertEquals(0, health.orderingPenalty("unknown"))
    }

    @Test
    fun singleFailurePenalizesInLaneOrderingWithoutOpeningCircuit() {
        val health = tracker()
        health.record("src", SourceSearchOutcome.FAILURE, 800)
        assertFalse(health.isCircuitOpen("src"))
        assertEquals(SourceSearchHealthTracker.RECENT_FAILURE_PENALTY, health.orderingPenalty("src"))

        health.record("src", SourceSearchOutcome.TIMEOUT, 9_000)
        assertFalse(health.isCircuitOpen("src"))
        assertEquals(SourceSearchHealthTracker.REPEATED_FAILURE_PENALTY, health.orderingPenalty("src"))

        health.record("src", SourceSearchOutcome.SUCCESS, 500)
        assertFalse(health.isCircuitOpen("src"))
        assertEquals(0, health.orderingPenalty("src"))
    }

    @Test
    fun stateSurvivesANewTrackerOnTheSameStorage() {
        val storage = InMemorySourceSearchHealthStorage()
        val first = tracker(storage)
        repeat(3) { first.record("src", SourceSearchOutcome.TIMEOUT, 15_000) }
        val second = tracker(storage)
        assertTrue(second.isCircuitOpen("src"))
        assertEquals(SourceSearchHealth.decode(first.snapshot("src").encode())!!.consecutiveFailures, 3)
    }
}
