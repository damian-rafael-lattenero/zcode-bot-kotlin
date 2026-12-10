package dev.lattenero.bot.channel

import dev.lattenero.bot.transport.CircuitBreakerOpen
import dev.lattenero.bot.transport.TgApi
import dev.lattenero.bot.transport.TgConfig
import dev.lattenero.bot.transport.TgHttpException
import dev.lattenero.bot.transport.TgOffset
import dev.lattenero.bot.transport.TgBreaker
import io.github.oshai.kotlinlogging.KotlinLogging
import kap.Delay
import kap.HeartbeatInterval
import kap.Kap
import kap.MaxDelay
import kap.Process
import kap.ProcessName
import kap.RestartDelay
import kap.RestartPolicy
import kap.Schedule
import kap.process
import kap.repeat
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** One Telegram update normalized into the dispatcher's shape (or skipped). */
sealed interface InboundUpdate {
    val updateId: Long
    val fromId: Long?

    /**
     * The owner's words. `messageId` is Telegram's own message id — the
     * F23 reactions (👀/✅) answer THE message, not a new one; 0 when a
     * shape ever arrives without it (the react guard then skips).
     */
    data class Message(
        override val updateId: Long,
        override val fromId: Long?,
        val text: String,
        val messageId: Long = 0,
    ) : InboundUpdate

    /**
     * A button tap (the markup hot-fix): `data` is the callback_data
     * (Python's R5 vocabulary), `callbackId` answers the tap's toast, and
     * `messageId` is the card the button lives on — a menu that edits in
     * place (the deploy picker) names THAT message, never a remembered one
     * (0 when the shape arrives without one: the menu births a fresh card).
     */
    data class Callback(
        override val updateId: Long,
        override val fromId: Long?,
        val callbackId: String,
        val data: String,
        val messageId: Long = 0,
    ) : InboundUpdate

    /**
     * ATTACHMENTS IN (30/10): the owner's photo or document, headed for
     * the agent — the wiring downloads it (the bot's own token, the Bot
     * API's getFile) into the daemon's state and rides the inbound frame's
     * attachments (localPath; the caption is the prompt's text). The SIZE
     * is Telegram's word (absent = unknown — the gate treats unknown as
     * passable; the honest refusals happen at the wiring).
     */
    data class Attachment(
        override val updateId: Long,
        override val fromId: Long?,
        val messageId: Long = 0,
        /** The wire's kind: «image» (photos) or «file» (documents). */
        val kind: String,
        val fileId: String,
        val filename: String,
        val mimeType: String,
        val sizeBytes: Long?,
        /** The photo/document caption — the prompt's text (empty when absent). */
        val caption: String,
    ) : InboundUpdate
}

/**
 * One poll cycle's outcome — the offset to confirm POST-dispatch (F2d's
 * at-least-once). [messages] counts what was DISPATCHED; [cursorLost]
 * (U9/F1) says this pass began with a cursor that was never live, so the
 * batch it fetched was consumed WITHOUT dispatching (see [Poller]).
 */
data class PollOutcome(
    val offset: Long,
    val messages: Int,
    val conflict: Boolean = false,
    val cursorLost: Boolean = false,
)

/**
 * The card a tap belongs to (`callback_query.message.message_id`). The
 * owner's cast law (10/12) forbids downcasts, so this stays total with
 * `is` narrowings — the boundary JSON is a foreign shape, the last-resort
 * case the law names — and any shape without the id answers 0 (an in-place
 * menu births a fresh card instead of editing a guessed message).
 */
private fun cardIdOf(callback: JsonObject): Long {
    val message = callback["message"]
    if (message !is JsonObject) return 0L
    val id = message["message_id"]
    return if (id is JsonPrimitive) id.longOrNull ?: 0L else 0L
}

/**
 * B3b's poller — getUpdates as a Kap Process, SHIPPED OFF (`poll` knob in
 * daemon.json, read at boot like the send knob). The sequencing rule is
 * ADR-001's single reader: TWO pollers on one token fight Telegram's 409,
 * so Python keeps the phone's reads until the retirement moment — then
 * `retire-python.nu` flips this knob on and unloads Python's agents, and
 * THIS process becomes the one reader.
 *
 * The cycle is Python's `AsyncPoller` shape in values: a SHORT long-poll
 * (3 s — hooks used to share the token; 3 s keeps the worst-case latency
 * bounded), the fail-closed owner filter, serial dispatch, and the
 * offset confirmed only AFTER the batch was dispatched (the 14/10 fix:
 * a crash mid-batch replays the batch, it never loses it). getUpdates
 * rides the shared breaker — when Telegram is down it fails fast and IS
 * the half-open probe; a 409 is POLICY, not an error: it means somebody
 * else still polls (the retirement's out-of-order case), the cycle logs
 * it LOUD and moves on.
 */
class Poller(
    private val api: TgApi,
    private val offsetFile: File,
    private val dispatch: suspend (TgConfig, InboundUpdate) -> Unit,
    private val breaker: TgBreaker = TgBreaker(),
    private val longPoll: Duration = 3.seconds,
    private val limit: Int = 100,
    /** The bot explains its own silences: a long getUpdates failure window ends with the apology. */
    private val onReconnected: suspend (MuteWindow) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * The wiring's E2 tap: one call per completed pass with its outcome
     * (a plain lambda — this module stays stdlib-pure).
     */
    private val onCycle: (PollOutcome) -> Unit = {},
    /**
     * U9/F1: the cursor was never live (absent = first run, corrupt = a
     * poisoned file) and a fetched batch was consumed WITHOUT dispatching.
     * The count is what was dropped; the OWNER hears it once (the honest
     * law: a silent drop is a lie by omission).
     */
    private val onCursorLost: suspend (Int) -> Unit = {},
) {
    private val mute = MuteTracker(clock)

    /**
     * The in-memory cursor FLOOR: the highest update_id this process has
     * already consumed. It outranks the file so a disk that could not take
     * the last save can never make THIS process re-dispatch a batch it
     * already ran (U9/F1's other half — a failing write is not a license
     * to replay /nuclear).
     */
    private var floor: Long = 0L

    /** One cycle: fetch → filter → dispatch → confirm the offset. */
    suspend fun cycle(cfg: TgConfig): PollOutcome {
        val outcome = runCycle(cfg)
        onCycle(outcome)
        return outcome
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException", "ReturnCount") // poison must not crash-loop (F35b)
    private suspend fun runCycle(cfg: TgConfig): PollOutcome {
        if (!cfg.configured) return PollOutcome(maxOf(floor, TgOffset.current(offsetFile)), 0)
        val cursor = TgOffset.read(offsetFile)
        val offset = maxOf(cursor.value, floor)
        // U9/F1: a cursor that was never LIVE reads as 0, and 0 makes
        // Telegram replay up to 24 h of updates — including every old
        // `/nuclear go` / `/deploy go`. The FIRST pass of a lost cursor
        // therefore CONSUMES the backlog without dispatching it (the
        // owner is told); later passes ride the in-memory floor and flow.
        val cursorLost = cursor.state != TgOffset.CursorState.LIVE && floor == 0L
        val (next, messages) = try {
            fetch(cfg, offset)
        } catch (e: CircuitBreakerOpen) {
            // policy, not error: the breaker is OPEN — an empty cycle; the
            // probe reopens on its own timeout. The phone is still deaf
            // while it lasts: the mute window EXTENDS, it does not close.
            mute.onFetchFailed()
            logger.warn { "getUpdates: breaker OPEN (${e.retryAfter}s) — empty cycle, the probe reopens it" }
            return PollOutcome(offset, 0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mute.onFetchFailed()
            logger.warn { "getUpdates failed: ${e.message}" }
            return PollOutcome(offset, 0, conflict = (e as? TgHttpException)?.code == CONFLICT)
        }
        mute.onFetchOk()?.let { window ->
            logger.warn { "poller RECOVERED after a ${window.toMs - window.fromMs}ms mute window — telling the owner" }
            onReconnected(window)
        }
        if (cursorLost) {
            logger.warn {
                "getUpdates cursor LOST (${cursor.state}) — ${messages.size} fetched update(s) consumed WITHOUT " +
                    "dispatching: a replay would re-run old commands (U9/F1); the cursor moves to $next"
            }
            saveCursor(next) // POST-consumption: the backlog dies HERE, never in the dispatcher
            notifyCursorLost(messages.size)
            return PollOutcome(next, 0, cursorLost = true)
        }
        for (message in messages) {
            // THE REPLAY FIX (4/11): an update that can KILL this daemon
            // mid-dispatch commits its cursor THROUGH ITSELF FIRST. If the
            // dispatch dies with the process (the nuclear ladder's own
            // self-kickstart, the deploy script's bootout), the restart
            // must not RE-DELIVER the update: every in-process single-flight
            // gate (nuclearGate, the deploy's consumed arm) dies with the
            // process and cannot protect across it (measured: nuclear fired
            // twice, deploys chained «many times» [translated]). Everything else keeps
            // the at-least-once post-commit law untouched.
            if (isSuicidal(message)) saveCursor(message.updateId + 1)
            try {
                dispatch(cfg, message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "dispatch crashed (moving on): update_id=${message.updateId}" }
            }
        }
        saveCursor(next) // POST-dispatch: at-least-once, never at-most-once
        return PollOutcome(next, messages.size)
    }

    /**
     * Confirms the cursor: the FLOOR first (in-process truth), then the
     * file. A failing save is logged and swallowed — the floor already
     * keeps this process from re-dispatching, so a read-only disk costs
     * durability across restarts, never a replay today.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // the floor is the guarantee; the disk is the nicety
    private fun saveCursor(next: Long) {
        floor = maxOf(floor, next)
        try {
            TgOffset.save(offsetFile, next)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) {
                "tg-offset SAVE FAILED at $next — the in-memory floor keeps this process from re-dispatching"
            }
        }
    }

    /** The owner's one honest line about the dropped backlog; cancellation is not ours to swallow. */
    @Suppress("TooGenericExceptionCaught") // the notice is a courtesy; ANY failure must keep the cycle going
    private suspend fun notifyCursorLost(dropped: Int) {
        try {
            onCursorLost(dropped)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "cursor-lost notice failed (the drop stands)" }
        }
    }

    /** fetch_updates: breaker around the call, offset advance over every update, the owner gate. */
    @Suppress("ReturnCount") // one guard per degrade: breaker, empty result, unreadable body
    private suspend fun fetch(cfg: TgConfig, offset: Long): Pair<Long, List<InboundUpdate>> {
        val params = buildJsonObject {
            put("offset", offset)
            put("timeout", longPoll.inWholeSeconds)
            put("limit", limit)
        }
        val result = breaker.call {
            api.call("getUpdates", params)
        }
        val updates = (result as? JsonObject)?.get("result") as? kotlinx.serialization.json.JsonArray
            ?: return offset to emptyList()
        var next = offset
        val messages = mutableListOf<InboundUpdate>()
        @Suppress("LoopWithTooManyJumpStatements") // the update ladder: one guard per skip
        for (u in updates) {
            val obj = u as? JsonObject ?: continue
            val updateId = obj["update_id"]?.let { (it as? JsonPrimitive)?.longOrNull } ?: continue
            next = maxOf(next, updateId + 1)
            normalize(cfg, obj, updateId)?.let(messages::add)
        }
        return next to messages
    }

    /**
     * normalize_update + from_owner in one pass: the update's message OR
     * callback_query, stamped with its update_id; the owner filter is
     * FAIL-CLOSED — with no owner_user_id in the config NOBODY gets
     * through (never the first message that arrives), and it gates the
     * BUTTON TAPS too (a button is a message).
     */
    @Suppress("ReturnCount") // normalize_update guard chain, one per line (Python shape)
    private fun normalize(cfg: TgConfig, update: JsonObject, updateId: Long): InboundUpdate? {
        val owner = cfg.ownerUserId
        if (owner == null) {
            logger.warn { "from_owner: config without owner_user_id — update discarded (fail-closed)" }
            return null
        }
        val from = { obj: JsonObject ->
            (obj["from"] as? JsonObject)?.get("id")?.let { (it as? JsonPrimitive)?.longOrNull }
        }
        val message = update["message"] as? JsonObject ?: update["edited_message"] as? JsonObject
        if (message != null) {
            val fromId = from(message)
            if (fromId != owner) return null
            val mid = (message["message_id"] as? JsonPrimitive)?.longOrNull ?: 0L
            val text = (message["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (text != null) {
                return InboundUpdate.Message(updateId = updateId, fromId = fromId, text = text, messageId = mid)
            }
            // ATTACHMENTS IN (30/10): the owner's photo or document — an
            // attachment update, downloaded and delivered by the wiring
            normalizeAttachment(message, updateId, fromId, mid)?.let { return it }
            return null
        }
        val callback = update["callback_query"] as? JsonObject ?: return null
        val callbackId = (callback["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val data = (callback["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val fromId = from(callback)
        if (fromId != owner) return null
        return InboundUpdate.Callback(
            updateId = updateId,
            fromId = fromId,
            callbackId = callbackId,
            data = data,
            messageId = cardIdOf(callback),
        )
    }

    /**
     * The media ladder (ATTACHMENTS IN): a well-formed photo (an ARRAY of
     * sizes — the largest is the one worth downloading), one of the TABLE's
     * single-object media shapes (voice, audio, video, video_note, sticker,
     * animation) or a document — the fork's own vocabulary speaks all four
     * kinds («image» | «audio» | «video» | «file»), and a dropped voice note
     * was pure silence (the owner, 13/11: «files, audio and images cannot
     * be sent» [translated]). Stickers and animations have no vocabulary slot
     * of their own: a sticker rides as «image» or «video» by its real mime
     * (the [stickerKind] selector), an animation as «video» — the shape's
     * own name (`sticker-…`, `animation-…`) and mime keep the truth. A
     * malformed shape (Telegram's `"photo":"x"` degenerate or an unnamed
     * document) is skipped — the cursor already advanced, the honest
     * silence is the log's. Nameless media take the update's own name;
     * named ones (audio, video, animation, document) keep Telegram's.
     */
    private fun normalizeAttachment(
        message: JsonObject,
        updateId: Long,
        fromId: Long?,
        mid: Long,
    ): InboundUpdate.Attachment? {
        val caption = (message["caption"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        return photoOf(message, updateId, fromId, mid, caption)
            ?: mediaOf(message, updateId, fromId, mid, caption)
            ?: documentOf(message, updateId, fromId, mid, caption)
    }

    /** The photo branch: the largest size is the one worth downloading. */
    @Suppress("ReturnCount") // one guard per skip + the verdict — the ladder's own shape
    private fun photoOf(
        message: JsonObject,
        updateId: Long,
        fromId: Long?,
        mid: Long,
        caption: String,
    ): InboundUpdate.Attachment? {
        val sizes = message["photo"] as? kotlinx.serialization.json.JsonArray ?: return null
        val largest = largestPhoto(sizes) ?: return null
        val fileId = largest.str("file_id") ?: return null
        return InboundUpdate.Attachment(
            updateId = updateId,
            fromId = fromId,
            messageId = mid,
            kind = "image",
            fileId = fileId,
            filename = "photo-$updateId.jpg",
            mimeType = "image/jpeg",
            sizeBytes = largest.long("file_size"),
            caption = caption,
        )
    }

    /** The table's single-object shapes — the first field that rides wins. */
    @Suppress("ReturnCount") // one guard per skip + the verdict — the ladder's own shape
    private fun mediaOf(
        message: JsonObject,
        updateId: Long,
        fromId: Long?,
        mid: Long,
        caption: String,
    ): InboundUpdate.Attachment? {
        for (shape in MEDIA_SHAPES) {
            val media = message[shape.field] as? JsonObject ?: continue
            val fileId = media.str("file_id") ?: return null // malformed: skipped, the log speaks
            return InboundUpdate.Attachment(
                updateId = updateId,
                fromId = fromId,
                messageId = mid,
                kind = shape.kindByMime?.invoke(media.str("mime_type")) ?: shape.kind,
                fileId = fileId,
                filename = (if (shape.named) media.str("file_name")?.takeIf { it.isNotBlank() } else null)
                    ?: shape.fallbackName(updateId),
                mimeType = media.str("mime_type") ?: shape.defaultMime,
                sizeBytes = media.long("file_size"),
                caption = caption,
            )
        }
        return null
    }

    /** The document branch: keeps Telegram's own name and mime. */
    @Suppress("ReturnCount") // one guard per skip + the verdict — the ladder's own shape
    private fun documentOf(
        message: JsonObject,
        updateId: Long,
        fromId: Long?,
        mid: Long,
        caption: String,
    ): InboundUpdate.Attachment? {
        val document = message["document"] as? JsonObject ?: return null
        val fileId = document.str("file_id") ?: return null
        return InboundUpdate.Attachment(
            updateId = updateId,
            fromId = fromId,
            messageId = mid,
            kind = "file",
            fileId = fileId,
            filename = document.str("file_name")?.takeIf { it.isNotBlank() }
                ?: "document-$updateId",
            mimeType = document.str("mime_type") ?: "application/octet-stream",
            sizeBytes = document.long("file_size"),
            caption = caption,
        )
    }

    /** The poller Process: one cycle per iteration, the long-poll inside the body is the pacing. */
    fun asProcess(
        config: () -> TgConfig,
        heartbeatEvery: Duration = 30.seconds,
        onHeartbeat: () -> Unit = {},
    ): Process<PollOutcome> =
        Kap { cycle(config()) }
            .repeat(Schedule.spaced(Delay(1.seconds)))
            .process(
                name = ProcessName("poller"),
                restart = RestartPolicy.exponential(base = RestartDelay(1.seconds), max = MaxDelay(15.seconds)),
                heartbeatEvery = HeartbeatInterval(heartbeatEvery),
                onHeartbeat = onHeartbeat,
                onRestart = { attempt, error, delay ->
                    logger.warn(error) { "poller cycle failed — restart ${attempt.value} in ${delay.value}" }
                },
            )

    internal companion object {
        const val CONFLICT = 409

        /**
         * The photo's LARGEST size row (the one the Bot API serves whole) — null
         * when none carries a file_id. Pixels first, bytes as the tiebreak.
         */
        internal fun largestPhoto(sizes: kotlinx.serialization.json.JsonArray): JsonObject? =
            sizes.mapNotNull { it as? JsonObject }
                .filter { it.str("file_id") != null }
                .maxWithOrNull(
                    compareBy(
                        { size -> (size.long("width") ?: 0L) * (size.long("height") ?: 0L) },
                        { size -> size.long("file_size") ?: 0L },
                    ),
                )
    }
}

/** The photo's LARGEST size row — PIXELS first (area), bytes only break the tie. */
internal fun largestPhoto(sizes: kotlinx.serialization.json.JsonArray): JsonObject? =
    sizes.mapNotNull { it as? JsonObject }
        .filter { it.str("file_id") != null }
        .maxWithOrNull(
            compareBy(
                { (it.long("width") ?: 0L) * (it.long("height") ?: 0L) },
                { it.long("file_size") ?: 0L },
            ),
        )

/**
 * THE SINGLE-OBJECT MEDIA SHAPES (13/11): the message fields that carry one
 * `{file_id, file_name?, mime_type?, file_size?}` object. Voice and video
 * notes arrive NAMELESS — the fallback names them by the update's own id;
 * audio, video and animation files keep Telegram's `file_name` when it
 * rides. The kinds are the fork's own vocabulary («audio» rides as a
 * multimodal block, «video» as the prompt's local path). Sticker (15/11)
 * and animation close the ladder's last silent drop: an animation IS a
 * video (the Bot API's own words); a sticker's kind follows its real mime
 * via [stickerKind] — a static webp is an «image», a video webm is a
 * «video» — so the fork's handler always receives bytes it can speak.
 */
private val MEDIA_SHAPES = listOf(
    MediaShape("voice", "audio", named = false, defaultMime = "audio/ogg") { id -> "voice-$id.oga" },
    MediaShape("audio", "audio", named = true, defaultMime = "audio/mpeg") { id -> "audio-$id" },
    MediaShape("video", "video", named = true, defaultMime = "video/mp4") { id -> "video-$id.mp4" },
    MediaShape("video_note", "video", named = false, defaultMime = "video/mp4") { id -> "video-note-$id.mp4" },
    MediaShape("sticker", "image", named = false, defaultMime = "image/webp", kindByMime = ::stickerKind) { id ->
        "sticker-$id"
    },
    MediaShape("animation", "video", named = true, defaultMime = "video/mp4") { id -> "animation-$id.mp4" },
)

/**
 * The sticker's vocabulary slot by its REAL mime: an `image/…` mime (the
 * static webp) rides as «image»; anything else (the `video/webm` video
 * stickers) rides as «video» — a webm inside an image block would be
 * bytes the vision path can't speak, a local path it can.
 */
internal fun stickerKind(mime: String?): String = if (mime?.startsWith("image/") == true) "image" else "video"

/** One [MEDIA_SHAPES] row: where the object rides, how to name it; [fallbackName] is LAST (the trailing lambda). */
private data class MediaShape(
    val field: String,
    val kind: String,
    val named: Boolean,
    val defaultMime: String,
    val kindByMime: ((String?) -> String)? = null,
    val fallbackName: (Long) -> String,
)

/**
 * THE SUICIDAL UPDATES (the offset law's OWN vocabulary, 4/11): the
 * updates whose dispatch can KILL this daemon — the nuclear ladder's
 * self-kickstart, /stop's hard half, the bot/both deploys' bootout of
 * THIS process. Deliberately SEPARATE from [isDestructiveTap]'s
 * DESTRUCTIVE vocabularies (that one is the owner gate, a different
 * concern — never merged): the `intr:/odp:/sst:/gfy` interrupts do NOT
 * kill this process, so they stay post-commit; `deploy` pre-commits
 * WHOLE (bare /deploy replaying the card twice is harmless, but a simple
 * law beats a clever one).
 */
private val SUICIDAL_COMMANDS = setOf("nuclear", "nuke", "stop", "deploy")
private val SUICIDAL_TAP_PREFIXES = listOf("nuc:", "stop:", "dep:")

/** True when dispatching [update] may kill this process → the cursor commits BEFORE it. */
internal fun isSuicidal(update: InboundUpdate): Boolean = when (update) {
    is InboundUpdate.Message -> {
        val cmd = BotCommands.parseCommand(update.text)?.first
        cmd != null && cmd in SUICIDAL_COMMANDS
    }

    // the tap prefixes PLUS the existing destructive verdict — a callback
    // whose data SPELLS the words (the fallback's own shapes) pre-commits too
    is InboundUpdate.Callback ->
        SUICIDAL_TAP_PREFIXES.any(update.data::startsWith) || isDestructiveTap(update.data)

    is InboundUpdate.Attachment -> false
}
