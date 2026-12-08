package dev.lattenero.bot.transport

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The per-chat WRITE budget — the last wall between a chatty render and
 * Telegram's flood control. Flood control counts EVERY write to the same
 * chat: sendMessage, editMessageText, deleteMessage and the rich/uploads.
 * 29/10 a shared token muted /stop for 11h; 2/12 the live card's reclaim
 * churn (928 births, ~20 edits/min) earned retry_after=30089.
 *
 * A sliding window of [capacity] writes per [windowMs]. The clock is
 * injected so the law is pinned deterministically; [tryAcquire] is the
 * edge (one mutex, one deque), the window arithmetic is the core.
 */
class WriteBudget(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val stamps: ArrayDeque<Long> = ArrayDeque()

    /**
     * Admits the write and records it. False = the window is full: the
     * caller SKIPS it (a render) or PARKS it (a notification) — never
     * queues a retry against the same full window.
     */
    suspend fun tryAcquire(): Boolean = mutex.withLock {
        val now = clock()
        prune(now)
        if (stamps.size >= capacity) return@withLock false
        stamps.addLast(now)
        true
    }

    /**
     * A READ-ONLY peek: would the next write be admitted right now? The
     * Sender pre-checks with it so a spent budget parks WITHOUT failing the
     * breaker (2/12: a local wall is not Telegram failing, and five denials
     * inside the breaker opened it — every render parked).
     */
    suspend fun hasRoom(): Boolean = mutex.withLock {
        prune(clock())
        stamps.size < capacity
    }

    /** Drops the stamps that left the window: the deque is monotone, so they are exactly its head. */
    private fun prune(now: Long) {
        stamps.removeAll { now - it >= windowMs }
    }

    companion object {
        /**
         * 20 writes per minute. Telegram's per-chat sustained line is
         * roughly 1 msg/s with ~20/min sustained; staying under it leaves
         * the room a human conversation needs.
         */
        const val DEFAULT_CAPACITY = 20
        const val DEFAULT_WINDOW_MS = 60_000L
    }
}

/**
 * The budget's refusal — OUR wall, not Telegram's no. The callers treat it
 * as a skip (renders) or a park (notifications); the retry loop must never
 * retry it (a local wall does not clear between two backoff steps).
 */
class WriteBudgetExceeded : Exception("per-chat write budget exhausted")
