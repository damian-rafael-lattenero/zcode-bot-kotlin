package dev.lattenero.bot.transport

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The per-chat write budget: the sliding window's arithmetic, pinned with
 * an injected clock — capacity, the exact edge of the window, and recovery.
 */
class WriteBudgetTest {

    private var now = 1_000L

    private fun budget(capacity: Int, windowMs: Long): WriteBudget =
        WriteBudget(capacity = capacity, windowMs = windowMs, clock = { now })

    @Test
    fun theWindowAdmitsCapacityAndRefusesTheNextWrite(): Unit = runTest {
        val b = budget(capacity = 3, windowMs = 60_000L)
        repeat(3) { assertTrue(b.tryAcquire(), "write ${it + 1} inside the capacity") }
        assertFalse(b.tryAcquire(), "the fourth write is a skip, never a queue")
        Unit
    }

    @Test
    fun theOldestStampLeavesTheWindowExactlyAtItsEdge(): Unit = runTest {
        val b = budget(capacity = 2, windowMs = 10_000L)
        assertTrue(b.tryAcquire())
        now += 4_000L
        assertTrue(b.tryAcquire())
        now += 6_000L // the first stamp is exactly one window old: it leaves
        assertTrue(b.tryAcquire(), "a slot freed at the window's edge")
        assertFalse(b.tryAcquire(), "the second stamp still counts")
        Unit
    }

    @Test
    fun theRefusalRecoversOnceTheWholeWindowSlides(): Unit = runTest {
        val b = budget(capacity = 1, windowMs = 1_000L)
        assertTrue(b.tryAcquire())
        assertFalse(b.tryAcquire())
        now += 1_000L
        assertTrue(b.tryAcquire(), "the window slid past the only stamp")
        Unit
    }
}
