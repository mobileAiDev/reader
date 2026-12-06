package com.ldp.reader.ui.activity

import com.ldp.reader.source.SourceContentTierPrepareResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchReadinessQueueTest {
    private fun keys(count: Int) = (0 until count).map { "book$it" }

    @Test
    fun runsAtMostTwoAtATimeTopVisibleFirst() {
        val queue = SearchReadinessQueue()
        queue.submitResults(keys(10))
        queue.onVisibleRange(0, 5)

        val first = queue.next(0L)

        assertEquals(listOf("book0", "book1"), first)
        assertTrue(queue.next(0L).isEmpty())
        assertEquals(ReadinessPriority.VISIBLE_TOP, queue.priorityOf("book2"))
        assertEquals(ReadinessPriority.VISIBLE, queue.priorityOf("book4"))
        assertEquals(ReadinessPriority.OFFSCREEN, queue.priorityOf("book7"))
    }

    @Test
    fun aClickedBookIsAlwaysNext() {
        val queue = SearchReadinessQueue()
        queue.submitResults(keys(10))
        queue.onVisibleRange(0, 5)
        queue.next(0L)
        queue.onClicked("book8")
        queue.onResult("book0", SourceContentTierPrepareResult.READY, 10L)

        assertEquals(listOf("book8"), queue.next(10L))
        assertEquals(ReadinessPriority.CLICKED, queue.priorityOf("book8"))
    }

    @Test
    fun aRetryOnlyBacksOffThatBookAndNeverRestartsReadyBooks() {
        val queue = SearchReadinessQueue()
        queue.submitResults(keys(4))
        queue.onVisibleRange(0, 3)
        assertEquals(listOf("book0", "book1"), queue.next(0L))
        queue.onResult("book0", SourceContentTierPrepareResult.READY, 100L)
        queue.onResult("book1", SourceContentTierPrepareResult.RETRY_LATER, 100L)

        assertEquals(listOf("book2", "book3"), queue.next(100L))
        assertEquals(ReadinessState.BACKOFF, queue.stateOf("book1"))
        assertEquals(ReadinessState.READY, queue.stateOf("book0"))
        assertEquals(2_100L, queue.nextRetryAtMs())
    }

    @Test
    fun backoffDoublesUpToTheCapAndExhaustsAfterMaxAttempts() {
        val queue = SearchReadinessQueue(maxConcurrency = 1, maxAttempts = 4)
        queue.submitResults(listOf("only"))
        var now = 0L
        val retryDelays = mutableListOf<Long>()
        repeat(4) {
            assertEquals(listOf("only"), queue.next(now))
            queue.onResult("only", SourceContentTierPrepareResult.RETRY_LATER, now)
            queue.nextRetryAtMs()?.let { retryAt ->
                retryDelays.add(retryAt - now)
                now = retryAt
            }
        }
        assertEquals(listOf(2_000L, 4_000L, 8_000L), retryDelays)
        assertEquals(ReadinessState.EXHAUSTED, queue.stateOf("only"))
        assertTrue(queue.isIdle())
    }

    @Test
    fun offscreenBooksOnlyRunWhenNothingVisibleIsWaiting() {
        val queue = SearchReadinessQueue()
        queue.submitResults(keys(6))
        queue.onVisibleRange(0, 2)
        assertEquals(listOf("book0", "book1"), queue.next(0L))
        queue.onResult("book0", SourceContentTierPrepareResult.READY, 1L)
        assertEquals(listOf("book2"), queue.next(1L))
        queue.onResult("book1", SourceContentTierPrepareResult.READY, 2L)

        assertEquals(listOf("book3"), queue.next(2L))
    }

    @Test
    fun visibleRangeChangesReprioritizeAndResubmittedKeysKeepTheirState() {
        val queue = SearchReadinessQueue()
        queue.submitResults(keys(10))
        queue.onVisibleRange(0, 2)
        queue.next(0L)
        queue.onResult("book0", SourceContentTierPrepareResult.READY, 1L)
        queue.onVisibleRange(6, 9)

        assertEquals(listOf("book6"), queue.next(1L))
        queue.submitResults(listOf("new") + keys(10))
        assertEquals(ReadinessState.READY, queue.stateOf("book0"))
    }

    @Test
    fun aCancelledRunReturnsToPendingWithoutUsingAnAttempt() {
        val queue = SearchReadinessQueue()
        queue.submitResults(listOf("a"))
        queue.next(0L)
        queue.onCancelled("a")
        assertEquals(ReadinessState.PENDING, queue.stateOf("a"))
        assertEquals(0, queue.maxAttemptsSeen())
    }

    @Test
    fun clickedBookKeepsQueueAlivePastBackgroundBudgetAndWakesFromBackoff() {
        val queue = SearchReadinessQueue(maxConcurrency = 1, maxAttempts = 2)
        queue.submitResults(listOf("bg", "clicked"))
        queue.onVisibleRange(0, 1)
        assertEquals(listOf("bg"), queue.next(0L))
        queue.onResult("bg", SourceContentTierPrepareResult.RETRY_LATER, 100L)
        assertEquals(listOf("clicked"), queue.next(100L))
        queue.onResult("clicked", SourceContentTierPrepareResult.RETRY_LATER, 200L)

        // Neither is clicked yet: hasClickedWork is false even while both are in backoff.
        assertEquals(false, queue.hasClickedWork())

        // Clicking wakes "clicked" out of backoff immediately and marks clicked work active.
        queue.onClicked("clicked")
        assertEquals(true, queue.hasClickedWork())
        assertEquals(ReadinessState.PENDING, queue.stateOf("clicked"))
        assertEquals(listOf("clicked"), queue.next(201L))
        queue.onResult("clicked", SourceContentTierPrepareResult.READY, 300L)
        assertEquals(false, queue.hasClickedWork())
    }
}
