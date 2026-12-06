package com.ldp.reader.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceSearchValidationHintsTest {
    private var now = 5_000_000L
    private val storage = InMemorySourceSearchValidationHintStorage()
    private val hints = SourceSearchValidationHints(storage = storage, clock = { now })

    @Test
    fun deterministicTitleMismatchIsRememberedForThirtyMinutes() {
        hints.recordNegative("src\nbook", "detail-title-mismatch")
        assertEquals("detail-title-mismatch", hints.freshNegative("src\nbook"))
        now += SourceSearchValidationHints.NEGATIVE_TTL_MS - 1
        assertEquals("detail-title-mismatch", hints.freshNegative("src\nbook"))
        now += 2
        assertNull(hints.freshNegative("src\nbook"))
    }

    @Test
    fun failedDetailRequestIsTreatedAsTransientWithAShortTtl() {
        hints.recordNegative("src\nbook", "detail-failed")
        assertEquals("detail-failed", hints.freshNegative("src\nbook"))
        now += SourceSearchValidationHints.TRANSIENT_NEGATIVE_TTL_MS + 1
        assertNull(hints.freshNegative("src\nbook"))
    }

    @Test
    fun onlyKnownNegativeOutcomesAreRecordedAndPositiveNeverSkips() {
        hints.recordNegative("a", "detail-catalog-unreadable")
        hints.recordNegative("b", "unvalidated")
        assertNull(hints.freshNegative("a"))
        assertNull(hints.freshNegative("b"))

        hints.recordPositive("c", "detail-catalog-tail-content", 1_200)
        assertNull(hints.freshNegative("c"))
        assertTrue(hints.hasFreshPositive("c"))
        now += SourceSearchValidationHints.POSITIVE_TTL_MS + 1
        assertFalse(hints.hasFreshPositive("c"))
    }

    @Test
    fun aLaterSuccessReplacesAnEarlierFailure() {
        hints.recordNegative("src", "detail-failed")
        hints.recordPositive("src", "detail-catalog-tail-content", 300)
        assertNull(hints.freshNegative("src"))
    }
}
