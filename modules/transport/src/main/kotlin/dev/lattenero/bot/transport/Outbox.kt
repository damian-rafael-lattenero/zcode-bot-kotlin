package dev.lattenero.bot.transport

import dev.lattenero.bot.contracts.OutboxItem
import dev.lattenero.bot.contracts.PyText
import io.github.oshai.kotlinlogging.KotlinLogging
import kap.catchingResult
import kap.fs.LockDeadline
import kap.fs.PollInterval
import kap.fs.Store
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val log = KotlinLogging.logger {}

/**
 * The outbox (utils/http.py _outbox_*): messages that failed to send
 * pile up here and the poller flushes them when the network comes back.
 *
 * The file contract is Python's outbox.json verbatim — a JSON array of
 * {"ts": int, "text": str} written with json.dump(ensure_ascii=False)
 * separators (PyText.jsonDumps) — so both bots can hold the queue
 * during the cutover. The cross-process read-modify-write is
 * [kap.fs.Store]: flock on a sidecar .lock (10 s deadline), the codec at
 * the boundary, the atomic whole-file write inside; sends ALWAYS run
 * outside the lock (the 15:47 self-deadlock lesson — flock is not
 * reentrant across fds).
 */
class Outbox(
    private val path: File,
    private val now: () -> Double = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val codec = object : Store.Codec<JsonElement> {
        override fun decode(text: String): JsonElement = Json.parseToJsonElement(text)
        override fun encode(value: JsonElement): String = PyText.jsonDumps(value)
    }

    private val store = Store(
        path,
        codec,
        LockDeadline(FLOCK_TIMEOUT),
        PollInterval(POLL),
        timeSource,
    )

    /**
     * Enqueues a message: text capped to CH_REPLY code points, the box keeps
     * the LAST [MAX_BOX]. [loud] rides the item (24/11): a key-moment
     * notification parked through a cooldown/breaker window used to drain
     * SILENT — the phone never buzzed for it. Silent items keep Python's
     * exact bytes (the flag appears only when true).
     */
    suspend fun put(text: String, loud: Boolean = false, markup: JsonObject? = null) {
        val item = buildJsonObject {
            put("ts", JsonPrimitive(now().toLong()))
            put("text", JsonPrimitive(PyText.take(text, CH_REPLY)))
            if (loud) put("loud", JsonPrimitive(true))
            // THE BUTTONS (2/12): a parked box replays with its 📸 row —
            // without it the drain delivered the words buttonless
            markup?.let { put("markup", it) }
        }
        try {
            store.update { box ->
                val list = (box as? JsonArray)?.toMutableList() ?: mutableListOf()
                list.add(item)
                JsonArray(list.takeLast(MAX_BOX))
            }
        } catch (e: IOException) {
            // the message is lost from the outbox but send already tried
            // 3 times — degrade with a log, never raise
            log.warn { "outbox_put: ${e.message}" }
        }
    }

    /**
     * The flush's swap: read the box, leave it empty, answer what was taken —
     * one lock acquisition, no window between the read and the clear.
     * Returns null when the flock deadline expires — nothing is lost, the
     * caller just waits for the next cycle.
     */
    suspend fun takeAll(): List<OutboxItem>? = try {
        val taken = store.swap { JsonArray(emptyList()) }
        (taken ?: JsonArray(emptyList())).asBox()
    } catch (e: IOException) {
        log.warn { "outbox_flush swap: ${e.message}" }
        null
    }

    /** Failed sends go back to the FRONT (they are the oldest). */
    suspend fun putBack(remaining: List<OutboxItem>) {
        if (remaining.isEmpty()) return
        try {
            store.update { box ->
                JsonArray(remaining.map { it.toJson() } + box?.asBox().orEmpty().map { it.toJson() })
            }
        } catch (e: IOException) {
            log.warn { "outbox_flush put_back (${remaining.size} lost): ${e.message}" }
        }
    }

    /**
     * The parked depth as a scrape reads it (E2's gauge): the box's array
     * size, 0 when the box is absent — the flush's own empty default. Read
     * WITHOUT the flock: every write lands as an atomic rename, so a reader
     * always sees one whole generation of the file.
     */
    fun depth(): Int = (readDirect() as? JsonArray)?.size ?: 0

    private fun readDirect(): JsonElement? =
        catchingResult { Json.parseToJsonElement(path.readText()) }.getOrNull()

    private fun JsonElement.asBox(): List<OutboxItem> =
        (this as? JsonArray)?.let { OutboxItem.Box.fromJson(it) } ?: emptyList()

    private fun OutboxItem.toJson(): JsonObject = buildJsonObject {
        put("ts", JsonPrimitive(ts))
        put("text", JsonPrimitive(text))
        if (attempts > 0) put("attempts", JsonPrimitive(attempts))
        if (loud) put("loud", JsonPrimitive(true))
        markup?.let { put("markup", it) }
    }

    companion object {
        const val MAX_BOX = 20
        const val FLOCK_TIMEOUT_S = 10.0
        private val POLL: Duration = 100.milliseconds
        private val FLOCK_TIMEOUT: Duration = FLOCK_TIMEOUT_S.seconds
        private const val MILLIS_PER_SECOND = 1000.0
    }
}
