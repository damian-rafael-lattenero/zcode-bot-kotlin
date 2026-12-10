package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText
import dev.lattenero.bot.transport.CH_REPLY
import dev.lattenero.bot.transport.TgConfig
import io.github.oshai.kotlinlogging.KotlinLogging
import kap.Behavior
import kap.Delay
import kap.HeartbeatInterval
import kap.Kap
import kap.MaxDelay
import kap.Process
import kap.ProcessName
import kap.RestartDelay
import kap.RestartPolicy
import kap.Schedule
import kap.Signal
import kap.bestEffort
import kap.evalGraph
import kap.process
import kap.repeat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * The turn's state between the channel and the phone: ONE current turn
 * (the subscribed task), folded by the PURE [reduce] over the
 * [RenderEvent] spine under a mutex. U5a: THE HUB IS THE FOLD'S EDGE —
 * every transition (a frame, a tap's retitle, a reconnect's resync, a
 * heartbeat, the staleness tick) is a [RenderEvent] into the same pure
 * step; no `.copy` mutation lives outside [reduce] anymore. This is the
 * visible escape hatch of policy §7 — the state is a value, the holder is
 * the scan's materialized accumulator (a kap `Behavior`: the fold's output,
 * held), and every transition is the reducer's (tested) decision.
 */
// the hub is the fold's edge: one method per honest verb (apply/pin/
// attach/retitle/resync…) that only ever EMITS the event — none extractable
@Suppress("TooManyFunctions")
class LiveHub(
    /**
     * B4's shadow tap (docs/u5-render-design.md 29/11): the hub's ACCEPTED
     * frames — the gate output, so divergence isolates the fold path, never
     * the gates — leave here with the stamp the fold used and the fold's
     * own post-state ([AcceptedFrame]). The tap NEVER suspends (tryEmit
     * into the daemon's DROP_OLDEST buffer): the send path owns this
     * mutex, the shadow may never gate it. Null (the default) = the
     * pre-B4 hub — the emission is one null check.
     */
    private val shadowTap: ((AcceptedFrame) -> Unit)? = null,
) {
    private val mutex = Mutex()

    /**
     * M2's TICK NUDGE: an attach asks for a draw NOW instead of waiting out
     * the 3s cadence (the owner's first frame must not depend on a clock).
     * kap 5.4.0's [Signal] since the dogfooding: one conflated wake, no
     * hand-rolled channel; a burst of taps is one draw.
     */
    private val beat = Signal()

    /** The card moved (a tap, an attach): draw on the next loop turn. */
    fun requestTick() {
        beat.send()
    }

    /** The publisher's beat: a nudge, or [every] of silence — whichever comes first. */
    suspend fun awaitBeat(every: Duration) {
        beat.awaitOr(Schedule.spaced(Delay(every)))
    }

    /** THE SCAN'S ACCUMULATOR — the fold's state, held. Written ONLY by [fold]. */
    private val states = Behavior.of<TurnLive?>(null)

    /**
     * THE SEALED MEMORY (11/11): the turns that sealed recently — a sealed
     * turn's late frames are the BUS's reburst, never new output. The ghost
     * re-seal re-spoke the conclusion (measured: the same taskId sealed twice
     * 9s apart; the re-delivered task_complete re-seeded a fresh fold and
     * sealed again). Each entry carries the turn's own start stamp: a
     * task_run_started with a STRICTLY NEWER stamp (a genuinely new turn —
     * a reburst carries the same stamp it always had) lifts the memory;
     * everything else for a sealed task stays dropped. Bounded, newest first.
     */
    private var recentlySealed: List<Pair<String, Long>> = emptyList()

    /**
     * A pinned card (a sa: attach's full form — the subagent's OWN session):
     * other tasks' events — the parent's among them — are DROPPED until the
     * pin lifts, or the single-task hub would flip the card back at the
     * parent's every event. The pin is the CARD'S IDENTITY (which message is
     * this), not render state: the fold's own state never carries it.
     */
    private var pinnedTaskId: String? = null

    /**
     * THE WATCH'S HOLD — the owner's explicit choice (a SwitchTask attach),
     * HUB state on purpose: a seal clears the fold whole and a fold-borne
     * hold died with it (measured 16:09-16:10 — the flip loop returned the
     * moment the watched turn sealed). Only the owner's next attach moves
     * it; only ☢️ nuclear wipes it.
     */
    private var heldTaskId: String? = null

    /**
     * The fold's one step — the ONLY writer of the accumulator. `differ`
     * only matters for the frame events (an edit's +N/−M); the verbs fold
     * with the house default, which they never touch.
     */
    private fun fold(event: RenderEvent, differ: LineDiffer): TurnLive? =
        states.update { state -> reduce(state, event, differ) }

    /**
     * One stream event folded in; answers the state after the fold.
     * The gates ARE the hub: pin → child-routing → hold → sealed memory →
     * lane scope → the fold, one guard each — the ladder's order is the law.
     */
    // one guard per gate — the ladder IS the shape
    @Suppress("CyclomaticComplexMethod")
    suspend fun apply(
        frame: ServerFrame.StreamEvent,
        nowMs: Long,
        differ: LineDiffer = SimpleLineDiffer,
    ): TurnLive? = mutex.withLock {
        // the pinned view owns the hub: drop everyone else's frames whole
        if (pinnedTaskId != null && frame.taskId != pinnedTaskId) return@withLock states.current
        // THE CHILD'S OWN STREAM (12/11): an auto-subscribed child session's
        // frames fold into the watched parent's child windows — NEVER a task
        // switch. A pinned or held child's own frames passed the gates above
        // (its card IS the child's turn; the attach skips this routing), and
        // every other child frame routes here: a thought/message chunk grows
        // the open dispatch lane's window, anything else (the child's own
        // tools, its seal, its errors) drops whole — the parent's Task close
        // tells that story, its report born open beneath the card.
        if (frame.taskId != pinnedTaskId && frame.taskId != heldTaskId && isSubagentSession(frame.taskId)) {
            return@withLock routeChild(frame, nowMs, differ)
        }
        // THE WATCH'S HOLD (5/11): an explicit attach is the owner's choice —
        // a previous task's still-subscribed running traffic never steals the
        // card back (the live flip-flop 15:13-16:10: born/REPLACED every few
        // seconds, «it works horribly, it does not unsubscribe» [translated],
        // «⛓️» in a loop). The hold is HUB state — it SURVIVES the watched turn's seal (a seal
        // nulls the fold; a fold-borne hold died with it and the loop
        // returned at the next traffic). The implicit pre-attach world holds
        // nothing and keeps the traffic-following law.
        if (heldTaskId != null && frame.taskId != heldTaskId) return@withLock states.current
        // THE SEALED MEMORY'S GATE (11/11): a sealed turn's late frames are
        // the reburst, never new output — dropped whole. Only a task_run_started
        // carrying a STRICTLY NEWER start stamp (a genuinely new turn; the
        // reburst carries the stamp it always had) lifts the memory, and it
        // leaves the memory on the way in.
        val sealedStamp = recentlySealed.firstOrNull { it.first == frame.taskId }?.second
        if (sealedStamp != null) {
            val isNewTurn = StreamEvents.type(frame.event) == StreamEvents.RUN_STARTED &&
                (sealedStamp == 0L || StreamEvents.startedAt(frame.event) > sealedStamp)
            if (!isNewTurn) return@withLock states.current
            recentlySealed = recentlySealed.filterNot { it.first == frame.taskId }
        }
        // THE LANE SCOPE IS THE FOLD'S (U5c): the card's own watchedLane —
        // a task switch is also a lane-switch (a foreign task's state
        // carries no scope), so the scope dies with the task by
        // construction, not by a second var to clear.
        val scope = states.current?.takeIf { it.taskId == frame.taskId }?.watchedLane
        // a lane-scoped card folds ONLY its subagent's events plus the root
        // tool's own lifecycle (arrival/close — the honest end signal)
        if (scope != null) {
            val ev = frame.event
            val passes = StreamEvents.parentToolUseId(ev) == scope ||
                StreamEvents.toolId(ev) == scope
            if (!passes) return@withLock states.current
        }
        // THE SHADOW'S RECEIPT (B4): the accepted frame leaves with the
        // stamp the fold used and the fold's own post-state — one tap,
        // never suspending (the send path owns this mutex; the shadow may
        // never gate it). Null with the knob off: one null check, zero work.
        val after = fold(classifyFrame(frame, nowMs), differ)
        shadowTap?.invoke(AcceptedFrame(frame, nowMs, after))
        after
    }

    /** The sa: attach's full form: the card IS the subagent's own turn stream. */
    suspend fun pin(taskId: String) {
        mutex.withLock { pinnedTaskId = taskId }
    }

    /**
     * THE CHILD'S ROUTING (12/11), extracted from [apply]'s gate ladder:
     * the frame's child topic names its agentId; the CURRENT state's open
     * dispatch lane that owns the child receives the delta as a
     * [RenderEvent.ChildStream], its tool frames as INNER lanes of that
     * dispatch ([foldChildTool]) — or the frame drops whole (the child's
     * own seal/errors stay the parent's Task close's business).
     * Caller holds [mutex].
     */
    private fun routeChild(frame: ServerFrame.StreamEvent, nowMs: Long, differ: LineDiffer): TurnLive? {
        val agentId = subagentAgentIdOf(frame.taskId)
        val lane = states.current?.tools
            ?.firstOrNull { it.status == null && it.subagentAgentId == agentId }
        val type = StreamEvents.type(frame.event)
        when {
            lane != null && (type == StreamEvents.THOUGHT || type == StreamEvents.MESSAGE) -> fold(
                RenderEvent.ChildStream(
                    laneId = lane.toolId,
                    thought = type == StreamEvents.THOUGHT,
                    delta = StreamEvents.content(frame.event),
                    nowMs = nowMs,
                ),
                differ,
            )

            lane != null && agentId != null &&
                (type == StreamEvents.TOOL_CALL || type == StreamEvents.TOOL_UPDATE) ->
                foldChildTool(frame, nowMs, lane, agentId, differ)
        }
        return states.current
    }

    /**
     * THE CHILD'S EXECUTIONS (15/11): the child topic's own tool frames —
     * the raw events the fork persists under the child session and routes to
     * its publisher — folded as the dispatch lane's INNER lanes, re-based
     * into the parent card's namespace (the re-base is the law, see the
     * helper): the owner READS what the child runs (the verb + its detail,
     * the shell's full command in the NOW line, the edit's +N/−M, the
     * close's output lines), not just the child's words. The seal still
     * drops — the dispatch close's report stays the verdict.
     * Caller holds [mutex].
     */
    private fun foldChildTool(
        frame: ServerFrame.StreamEvent,
        nowMs: Long,
        lane: ToolLive,
        agentId: String,
        differ: LineDiffer,
    ) {
        val parentTaskId = states.current?.taskId ?: return
        fun rebase(tool: ToolCall) = tool.copy(
            toolId = childToolLaneId(agentId, tool.toolId),
            parentToolUseId = lane.toolId,
            subagentAgentId = agentId,
        )
        when (val classified = classifyFrame(frame, nowMs)) {
            is RenderEvent.ToolOpen -> fold(
                classified.copy(taskId = parentTaskId, tool = rebase(classified.tool)),
                differ,
            )

            is RenderEvent.ToolRunning -> fold(
                classified.copy(taskId = parentTaskId, tool = rebase(classified.tool)),
                differ,
            )

            is RenderEvent.ToolClose -> fold(
                classified.copy(taskId = parentTaskId, tool = rebase(classified.tool)),
                differ,
            )

            else -> Unit // a non-tool shape under the tool ladder: nobody's lane
        }
    }

    /** Back to the whole-task world — a t: attach lifts any pin. */
    suspend fun unpin() {
        mutex.withLock { pinnedTaskId = null }
    }

    /** The pin's current target — tests and the tap's own bookkeeping. */
    suspend fun peekPin(): String? = mutex.withLock { pinnedTaskId }

    /** A sa: attach: the card speaks ONLY that subagent's stream (subagent implements task). */
    suspend fun attachLane(laneId: String) {
        mutex.withLock { fold(RenderEvent.ScopeLane(laneId), SimpleLineDiffer) }
    }

    /** Back to the whole task's stream (a t: attach clears any lane scope). */
    suspend fun watchTask() {
        mutex.withLock { fold(RenderEvent.WatchTask, SimpleLineDiffer) }
    }

    /**
     * THE ATTACH'S INSTANT SWITCH (4/11): the tapped task becomes the watched
     * turn NOW — an idle task never receives a frame, so without this the
     * card (and the 🎯 mark that reads the fold) stayed on the previous task
     * until its next event. The next tick's task-switch law does the rest:
     * the old card seals once, the tapped task's card is born. [nowMs]
     * stamps the seed — the attach IS a real event (the 5/11 blank card:
     * an unstamped seed's silence counted from the epoch).
     */
    suspend fun watchTaskId(taskId: String, nowMs: Long = 0L) {
        mutex.withLock {
            heldTaskId = taskId // the hold moves with the owner's newest tap
            fold(RenderEvent.SwitchTask(taskId, nowMs), SimpleLineDiffer)
        }
    }

    /** The current lane scope — read FROM the fold (the sa: tap's resolution and tests). */
    suspend fun watchedLaneId(): String? = mutex.withLock { states.current?.watchedLane }

    /**
     * The card's real title, resolved OUTSIDE the stream (the fork's
     * session_info_update never carries it for some sessions — the
     * history's tasks-index does): retitle the watched turn in place, the
     * next tick renders and seals with the honest name.
     */
    suspend fun retitle(taskId: String, title: String) {
        mutex.withLock { fold(RenderEvent.Retitle(taskId, title), SimpleLineDiffer) }
    }

    /** A reconnect's resync: the lost events stay lost, the state re-baselines.
     *  The SEALED blocks survive (they are complete real text — a gap cuts
     *  the seam, never a sealed box — and the feed already spoke them);
     *  the live windows die (a tail/pending spanning the gap would render
     *  a continuity that no longer exists — and the reconnect's catch-up
     *  burst would double onto them). */
    suspend fun resync(taskId: String) {
        mutex.withLock { fold(RenderEvent.Resync(taskId), SimpleLineDiffer) }
    }

    /**
     * THE WATCHDOG'S RE-ARM (10/11): a resubscribe on a LIVE turn re-baselines
     * the live windows — the answer's tail + pending prose AND the thinking's
     * tail + pending accumulator (one Thought delta writes both of the
     * thinking's: a re-stated delta doubles whichever survives). The fork's
     * subscribe burst re-states the in-flight streamed content, and windows
     * that survived it would double (the duplicated violet segments the owner
     * read). Fold BEFORE the resubscribe fires: the windows are empty when
     * the burst lands.
     */
    suspend fun rebase(taskId: String) {
        mutex.withLock { fold(RenderEvent.StreamRebase(taskId), SimpleLineDiffer) }
    }

    /**
     * The stream heartbeat's seq accounting — NOTHING else moves. The
     * keepalive consumes the connection's seq counter (the fork's own
     * law), so without this every quiet stretch reads as a lost-event gap
     * and the resync wipes the accumulating CoT (measured live 31/10: the
     * blocks never reached 3000). lastEventAtMs NEVER moves: the heartbeat
     * proves the BUS, not the model — a quiet model stays honestly quiet.
     */
    suspend fun keepalive(taskId: String, seq: Long) {
        mutex.withLock { fold(RenderEvent.Keepalive(taskId, seq), SimpleLineDiffer) }
    }

    /**
     * THE STALENESS TICK (U5a, the design's law 2): the publisher's
     * cadence folds a [RenderEvent.Tick] — the card's age becomes STATE
     * ([TurnLive.staleMs]); the watchdog reads the fold's staleness, never
     * computes its own.
     */
    suspend fun tick(nowMs: Long) {
        mutex.withLock { fold(RenderEvent.Tick(nowMs), SimpleLineDiffer) }
    }

    /**
     * A collapsed output box was born (U5b): the feed spoke it, the send
     * flew — the born fact (id, header, pages, message id, fence language,
     * and the page the message SHOWS — a born-open report's 0) folds.
     */
    suspend fun boxBorn(
        taskId: String,
        boxId: Int,
        header: String,
        pages: List<String>,
        messageId: Long,
        language: String? = null,
        page: Int = BoxLive.FOLDED,
    ) {
        mutex.withLock {
            fold(
                RenderEvent.BoxBorn(taskId, boxId, header, pages, messageId, language, page),
                SimpleLineDiffer,
            )
        }
    }

    /**
     * THE PAGER'S TAP (U5b): the box's message shows [pageIndex] now — the
     * edit landed; the fold mirrors it (the fact, not the request).
     */
    suspend fun page(boxId: Int, pageIndex: Int) {
        mutex.withLock { fold(RenderEvent.Page(boxId, pageIndex), SimpleLineDiffer) }
    }

    suspend fun peek(): TurnLive? = mutex.withLock { states.current }

    /**
     * THE SEALED BOXES' ARCHIVE: a box's MESSAGE outlives the turn that
     * spoke it — its buttons must keep opening pages after the seal (the
     * old registry survived it; the fold's Clear is the LIVE world's
     * reset, not the chat's). A box id is turn-unique by construction
     * (task hash + birth order), so merging seals never collides. /nuclear
     * (clear with no sealedTaskId) wipes it: nothing survives a ☢️.
     */
    private var sealedBoxes: List<BoxLive> = emptyList()

    /** A box by wire id — the LIVE turn's first, then the sealed archive. */
    suspend fun box(boxId: Int): BoxLive? = mutex.withLock {
        states.current?.boxes?.firstOrNull { it.boxId == boxId }
            ?: sealedBoxes.firstOrNull { it.boxId == boxId }
    }

    /**
     * After the seal is published the turn is spent; /nuclear also lands
     * here. A pin dies with ITS OWN card — [sealedTaskId] names the turn
     * that sealed. Measured live 2/11 22:48: the owner attached a child,
     * the PARENT's turn sealed six seconds later, and the blanket reset
     * stole the pin — /steer then flew to the parent he was not reading.
     * null keeps the nuclear semantics (everything dies).
     */
    suspend fun clear(sealedTaskId: String? = null): Unit = mutex.withLock {
        sealedBoxes = if (sealedTaskId == null) {
            emptyList()
        } else {
            // newest seal first; the archive is bounded like the live list
            (states.current?.boxes.orEmpty() + sealedBoxes).distinctBy { it.boxId }.take(SEALED_BOX_CAP)
        }
        if (sealedTaskId != null) {
            // THE SEALED MEMORY WRITES ITSELF (11/11): the turn that sealed
            // enters the reburst gate carrying its own start stamp — the
            // discriminator between the reburst's head and a genuinely new
            // turn's head. Bounded, newest first.
            val stamp = states.current?.startedAtMs ?: 0L
            recentlySealed = (listOf(sealedTaskId to stamp) + recentlySealed).take(SEALED_MEMORY_CAP)
        }
        fold(RenderEvent.Clear, SimpleLineDiffer)
        if (sealedTaskId == null || pinnedTaskId == sealedTaskId) pinnedTaskId = null
        if (sealedTaskId == null) heldTaskId = null // ☢️ nuclear: everything dies
        if (sealedTaskId == null) recentlySealed = emptyList() // ☢️ nuclear: every gate dies with it
    }

    private companion object {
        /** The sealed archive's ceiling — the chat's own scrollback is the real limit. */
        const val SEALED_BOX_CAP = 120

        /**
         * The sealed memory's ceiling (11/11): the last sealed task ids the
         * reburst gate remembers. A session's next REAL turn lifts its own
         * entry long before eviction would matter.
         */
        const val SEALED_MEMORY_CAP = 32
    }
}

/**
 * THE STALE HORIZON (22/11): past this silence a live turn's card seals as
 * a corpse (the zombie's frozen-card lesson) — 15 min: far past the
 * watchdog's resubscribe chances, far under any legitimate quiet stretch a
 * working model produces.
 */
internal const val STALE_SEAL_MS = 900_000L

/**
 * THE FEED'S BATCHING (2/12 — the flood law): consecutive PLAIN feed
 * messages (no page, no CoT block, no button) coalesce into as few sends as
 * the reply cap allows; every INTERACTIVE message keeps its own send and
 * its own doors. Pure: the run split and the packing are values, tested
 * without a socket.
 */
internal object FeedBatch {

    sealed interface Run {
        data class Plain(val texts: List<String>) : Run
        data class One(val msg: FeedMessage) : Run
    }

    /** The feed in order, adjacent plain messages folded into one run. */
    fun runs(feed: List<FeedMessage>): List<Run> =
        feed.fold(emptyList()) { acc, msg ->
            if (msg.isInteractive()) {
                acc + Run.One(msg)
            } else {
                when (val last = acc.lastOrNull()) {
                    is Run.Plain -> acc.dropLast(1) + Run.Plain(last.texts + msg.text)
                    else -> acc + Run.Plain(listOf(msg.text))
                }
            }
        }

    /** Packs the plain texts into sends no longer than [cap] code points. */
    fun pack(texts: List<String>, cap: Int = CH_REPLY): List<String> =
        texts.fold(emptyList()) { acc, text ->
            val last = acc.lastOrNull()
            if (last != null && PyText.cpLength(last) + GAP_CP + PyText.cpLength(text) <= cap) {
                acc.dropLast(1) + (last + "\n\n" + text)
            } else {
                acc + text
            }
        }

    private fun FeedMessage.isInteractive(): Boolean =
        pages != null || block != null || editPath != null || png != null || pngCommand != null

    /** The "\n\n" between two coalesced messages. */
    private const val GAP_CP = 2
}

/**
 * THE CARD IS THE PROCESS, THE FEED IS THE DATA (the owner's root law,
 * 2/11: «separate the data from the process properly — the process must always
 * be visible, the data must be shown in an orderly way» [translated]). THE CARD: one
 * Telegram message born at the turn's start carrying the WORKING header
 * (the elapsed since the real start) and the NOW line (verb + target +
 * that tool's own elapsed) — and it is EDITED IN PLACE on every real
 * frame (a clock-only render waits the one-minute heartbeat): nothing
 * the bot says may bury the process. The card follows the feed down only
 * on the feed's own swap (2/12). Honest about lag: the redraw rides the
 * 3s tick and the change law (a quiet render moves nothing), and under a
 * 429 window the card stays where it is — stale but present, never missing.
 * At `task_complete` the seal speaks
 * the one-line record and the turn's ORGANIZED DIGEST (the steps with
 * their tools, the conclusion marked ✅ — [TurnDigest]).
 *
 * THE TRANSCRIPT FEED (the owner's 30/10 order: «I want to SEE the files,
 * read the bash commands…» [translated]): every tick drains [TranscriptFeed]'s
 * diff — each tool CLOSE becomes its own message with its real content,
 * and each sealed CoT block becomes a COLLAPSED message (header + button,
 * never the text); plain one-liners coalesce (2/12). The card SWAPS
 * (delete → feed → re-birth last) at most once a minute, only when the
 * feed spoke. The tap on a collapsed message EXPANDS THE BLOCK IN PLACE
 * ([toggle], 2/11: «the place for the text to appear IS IN THE BUTTON» [translated]),
 * another tap re-collapses. The level ([FeedVerbosity], read PER TICK
 * from the injected setting — policy §7: the publisher never reads files)
 * gates: SUMMARY speaks nothing (the card STILL renders — the process is
 * never hidden), NORMAL collapsed blocks + closes, VERBOSE adds the tool
 * OPEN one-liners. Verbose is the DEFAULT.
 */
// The publisher's ladder: one function per duty (birth, feed, seal, watchdog,
// prize cache) — the split is the state machine's shape, not duplication.
// LargeClass rides the same rationale: the class IS the turn's state machine;
// its own split (card / feed / seal) is a refactor of its own, not a side
// effect of the 📸 door.
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class LivePublisher(
    private val hub: LiveHub,
    private val telegram: LiveTelegram,
    private val config: () -> TgConfig,
    private val channelAlive: () -> Boolean,
    private val speak: suspend (text: String, markup: JsonObject?) -> Long?,
    /**
     * THE CLASSIC THROAT (24/11): the same lane through `sendMessage` — the
     * CODE boxes and the file viewer ride it because a rich `pre` wraps long
     * lines on the client and the classic `<pre>` scrolls. Defaults to
     * [speak] for the unwired/test double.
     */
    private val speakPlain: suspend (text: String, markup: JsonObject?) -> Long? = speak,
    /**
     * THE IMPORTANT THROAT (2/12, the owner's partition): the seal's record,
     * digest and answer are the turn's IMPORTANT words — they ride the
     * commands lane, so the chat with questions, notifications and
     * management never drowns in render spam. Defaults to [speak] (one
     * throat: the pre-firehose behavior, byte for byte).
     */
    private val speakImportant: suspend (text: String, markup: JsonObject?) -> Long? = speak,
    private val speakImportantPlain: suspend (text: String, markup: JsonObject?) -> Long? = speakPlain,
    /**
     * THE CARBON DIGEST (the owner, 3/12: «a carbon image of a well formed
     * string, tables super nice to see, beautiful» [translated]): the turn's
     * voice as ONE card ([CarbonText.digest]) painted by the edge. Null
     * answer (knob off, render or upload failed) keeps the HTML pages —
     * a dead silicon never costs the turn its words. Null default = off.
     */
    private val speakCarbon: suspend (card: CarbonDoc, markup: JsonObject?) -> Long? = { _, _ -> null },
    /**
     * The per-tool CLOSE renderer (injected — the daemon passes the
     * SPECTATOR's ToolBox, the same renderer the final transcript uses):
     * the feed's tool-close message's real content. A blank render (or
     * an input-less lane) falls back to the feed's honest one-liner.
     */
    private val toolBox: (ToolLive) -> String = { "" },
    /**
     * THE TURN'S ORGANIZED VOICE (injected like [resolveTitle]): the
     * snapshot's [TurnVoice] — the merged turn's steps, the tool each
     * followed, the trailing conclusion. The seal speaks its digest; a null
     * answer falls back to the fold's own projection ([TurnDigest.ofFold]).
     */
    private val finalTurn: suspend (taskId: String) -> TurnVoice?,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The per-action verbs — the wiring injects the spectator's classification map. */
    private val verbs: ToolVerbifier = ToolVerbs.MINIMAL,
    /**
     * The REAL title's source (injected like [finalAnswer]): the history's
     * tasks-index — the stream's session_info_update title never arrives
     * for some sessions and the card wore the sid's tail. Null answer =
     * the honest fallback stays (nothing invented).
     */
    private val resolveTitle: suspend (taskId: String) -> String? = { null },
    /**
     * The stream watchdog's tooth (injected): re-issues the task's
     * subscription — the fork's continuous bus dies mid-run (measured 30/10
     * twice: burst on subscribe, then silence on a LIVE turn) and the
     * resubscribe flushes a fresh burst that re-lights the card.
     */
    private val resubscribe: suspend (taskId: String) -> Unit = {},
    /** The durable message id — the boot-time ORPHAN SEAL reads it (LiveOrphanStore). */
    private val orphanStore: LiveOrphanStore? = null,
    /**
     * THE PRE-RESTART ORPHAN, captured at CONSTRUCTION (the 22/11 seal
     * race, measured live: this process's own births OVERWRITE the pointer
     * file as soon as the stream feeds — a boot landing mid-turn then
     * sealed the LIVE card 30 s after its birth, killing the view). The
     * capture happens before any birth can run; sealOrphan edits THIS
     * record and never re-reads the store.
     */
    private val bootOrphan: LiveOrphanStore.Live? = orphanStore?.readLast(),
    /**
     * The transcript feed's level — read PER TICK (the daemon injects the
     * file-backed store; tests and unwired daemons the in-memory default).
     */
    private val verbosity: VerbositySetting = VolatileVerbosity(),
    /**
     * THE PRIZE SOURCE (the owner, 3/11): a CACHED read of the coding
     * plan's gifts (the daemon injects the channel query). Refreshed every
     * [GIFTS_REFRESH_MS]; the card shows «Prizes» while a turn runs and
     * the snapshot is younger than [GIFTS_STALE_MS]. Null/empty = silence.
     */
    private val gifts: suspend () -> GiftsMenu.Gifts? = { null },
    /**
     * THE SEAL TAP (the owner's 🔔 moments): the daemon's notifications
     * ride the SAME seal this card speaks — the facts are the seal's own
     * ([SealFacts]), nothing is re-queried, the turn is never re-read.
     * The tap NEVER breaks the seal: its failure is one log line and the
     * card's cleanup runs untouched.
     */
    private val onSeal: suspend (SealFacts) -> Unit = {},
    /**
     * THE 📸 SHOTS (the owner, 25/11): every code-bearing message earns an
     * on-demand image door — the text rides the button's registry id and
     * silicon draws it ONLY when the owner taps (a stream of photos would
     * risk the bot's account). Null = the door stays off (tests, unwired).
     */
    private val pngShots: PngShots? = null,
    /**
     * The recipe for the NON-box closes (edit/write diffs): the daemon's
     * ToolBox owns the material. Null answer = that close stays buttonless.
     */
    private val pngShotOf: (ToolLive) -> PngRender.Shot? = { null },
    /**
     * THE VIOLET VOICE's knob (the owner, 5/11, daemon.json `rich_voice`):
     * the digest's steps, the CoT blocks and the final answer travel as
     * rich messages — pullquote/pre/expandable blocks (Bot API 10.x), ONE
     * rich message per digest page, each send falling back to the HTML
     * blockquote on any rejection. false = the pre-feature shapes (plain
     * texts, the toggle buttons).
     */
    private val richVoice: Boolean = true,
) : CoTTaps, BoxTaps {

    /** the message being edited — the publisher's only mutable cell (§7 escape hatch). */
    @Volatile
    private var statusMessageId: Long? = null
    private var statusTaskId: String? = null
    private var lastText: String = ""
    private var sealed = false
    private var orphanChecked = false
    private var titleResolvedFor: String? = null
    /** The watchdog's last bark — one resubscribe per silence episode. */
    private var lastWatchdogAtMs: Long = 0
    /** The feed's seen pointer — the last turn snapshot the transcript already spoke. */
    private var feedSeen: TurnLive? = null
    /** The prize snapshot + its freshness stamps (see [gifts]). */
    private var giftsSnapshot: GiftsMenu.Gifts? = null
    private var giftsAttemptAtMs: Long = 0
    private var giftsOkAtMs: Long = 0

    /**
     * THE WRITE CLOCK (2/12): one immutable value, replaced whole — a failed
     * edit waits the heartbeat instead of hammering every 3 s tick, the last
     * rendered FRAME stamp is the only "the card really changed" signal (the
     * seconds are not news), and the ping's floor is one a minute.
     */
    private data class CardWrites(
        /** Null = never: the first write is always due, whatever clock the caller injects. */
        val lastEditAtMs: Long? = null,
        val lastRenderedEventAtMs: Long? = null,
        val lastPingAtMs: Long? = null,
    )

    private val cardWrites = Behavior.of(CardWrites())

    /**
     * THE CoT REGISTRY (the collapsed blocks' tap world) — built lazily
     * on the publisher's telegram edit leg. All access rides [tickMutex]
     * (the taps land here too): the registry itself stays a plain holder.
     * (The TOOL OUTPUT boxes' world is NOT a registry anymore — U5b moved
     * it into the fold: [RenderState.boxes].)
     */
    private val cotBlocks = CotBlocks { messageId, text, markup ->
        telegram.editPlain(config(), messageId, text, markup)
    }

    /**
     * The ORPHAN SEAL — this process's FIRST tick after a restart edits
     * the frozen pre-restart status message once with the honest terminal
     * text (a restart must never leave a lying "thinking..." behind) and
     * burns the pointer. Runs before any birth: the seal and this boot's
     * own message are different messages.
     */
    private suspend fun sealOrphan(cfg: TgConfig) {
        if (orphanChecked) return
        orphanChecked = true
        // the CONSTRUCTION-TIME capture (see bootOrphan): births of this boot
        // may have overwritten the store since — they are THIS process's live
        // views, never orphans, and must not be sealed
        val orphan = bootOrphan
        if (orphan == null) {
            orphanStore?.clear() // a stale unreadable pointer dies with the boot
            return
        }
        orphanStore?.clear()
        if (telegram.editPlain(
                cfg,
                orphan.messageId,
                "⛓️ lost turn — the bot restarted (nuclear/crash) and this card was left orphaned. " +
                    "The real state is in the app; a new text opens the live view again.",
            )
        ) {
            logger.info { "live view ORPHAN sealed: message_id=${orphan.messageId} taskId=${orphan.taskId}" }
        }
    }

    /**
     * The prize cache's refresh: ONE read per [GIFTS_REFRESH_MS]. A failed
     * read keeps the last snapshot only while it is younger than
     * [GIFTS_STALE_MS] — after that the card says nothing (honest silence,
     * never a stale claim).
     */
    private suspend fun refreshGifts(nowMs: Long) {
        if (nowMs - giftsAttemptAtMs < GIFTS_REFRESH_MS) return
        giftsAttemptAtMs = nowMs
        // The 5.6 error envelope: an ordinary failure is reported and dropped,
        // a cancellation rethrows by construction (never the runCatching trap).
        val snapshot = Kap { gifts() }
            .bestEffort { error -> logger.debug(error) { "gifts refresh failed (best effort)" } }
            .evalGraph() ?: return
        giftsSnapshot = snapshot
        giftsOkAtMs = nowMs
    }

    /** The card's prize line — rendered per tick (live countdown), age-gated. */
    private fun giftsForCard(nowMs: Long): String? {
        val snapshot = giftsSnapshot
        return if (snapshot == null || nowMs - giftsOkAtMs > GIFTS_STALE_MS) {
            null
        } else {
            GiftsMenu.workingLine(snapshot, nowMs)
        }
    }

    /**
     * One tick of the never-silence clock. MUTEXED: the scheduled ~3s
     * process and (once the CoT collapse lands) the block taps all land
     * here — the cells (statusMessageId, lastText, the CoT registry) are
     * the publisher's only mutable state and a tap must never race a seal.
     */
    suspend fun tick() = tickMutex.withLock { tickLocked() }

    // the tick ladder (boot seal → title → birth → replace → seal → park → edit)
    // IS the publisher: one guard per step, splitting it hides the order
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private suspend fun tickLocked() {
        val cfg = config()
        if (!cfg.configured) return
        sealOrphan(cfg) // the first tick's boot duty, before anything else
        // THE STALENESS TICK (U5a, the design's law 2): the tick is a
        // RenderEvent — the fold reduces the card's age INTO the state; the
        // watchdog below reads the fold's staleness, never computes its own.
        val now = clock()
        hub.tick(now)
        val peeked = hub.peek()
        if (peeked == null) {
            // the hub went empty (a spent seal's cleanup, a ☢️ nuclear): the
            // fold's Clear already took the turn with the world
            return
        }
        var state: TurnLive = peeked
        refreshGifts(now)
        // THE ATTACH'S AWAIT (5/11): an explicitly-attached IDLE session
        // births its honest card («no turn running now») — the old
        // law left the owner staring at NOTHING after every sa: attach to a
        // stored child whose turn was over
        // the fold's own staleness (the Tick event reduced it) — the same
        // clock the card renders with, held in state, not a side channel.
        // Hoisted above the birth: THE STALE GATE (22/11) reads it too — a
        // corpse past the stale seal never RE-BIRTHS its card while silent.
        val silenceMs = state.staleMs ?: (now - (state.lastEventAtMs ?: 0))
        // an unborn view births while a turn runs AND the silence sits under
        // the stale horizon — a sealed corpse stays quiet until a real frame
        val birthable = (state.phase != TurnPhase.Idle || state.attachAwaited) && silenceMs < STALE_SEAL_MS
        if (statusMessageId == null && birthable) {
            // THE REAL TITLE (the owner's 30/10 verdict: «644150daf013» in
            // his card's head): ONE resolution attempt per turn, exactly at
            // the birth tick — the birth message and every render/seal then
            // carry the honest name. Not before: an Idle turn (a stray
            // usage_update) must not burn the attempt before the card exists.
            if (titleResolvedFor != state.taskId) {
                titleResolvedFor = state.taskId
                if (LiveTurn.isFallbackTitle(state.taskId, state.title)) {
                    resolveTitle(state.taskId)?.takeIf { it.isNotBlank() }?.let { real ->
                        hub.retitle(state.taskId, real)
                        state = hub.peek() ?: return
                    }
                }
            }
            // the FIRST message is already the process card: the render,
            // not a placeholder
            tryBirth(cfg, state, LiveTurn.render(state, now, channelAlive(), verbs, giftsForCard(now)))
        }
        // THE STREAM WATCHDOG: a live turn with a long silence is the fork's
        // dead bus, not a quiet model (measured 30/10 twice — burst on
        // subscribe, then silence on a LIVE turn). One resubscribe per
        // silence episode flushes a fresh burst and the card moves again; a
        // legitimately quiet stretch re-subscribes harmlessly (same task,
        // same stream); Done cards never bark.
        // an awaited attach (an idle session, no turn running) has no bus to
        // revive — its honest silence is the card's own words
        val barkable = state.phase !is TurnPhase.Done && !state.attachAwaited
        if (
            barkable &&
            silenceMs > STREAM_WATCHDOG_SILENCE_MS &&
            now - lastWatchdogAtMs > STREAM_WATCHDOG_SILENCE_MS
        ) {
            lastWatchdogAtMs = now
            hub.rebase(state.taskId) // the windows die FIRST — the burst must rebuild, not double
            resubscribe(state.taskId)
            val silenceSecs = silenceMs / MS_PER_SEC
            logger.info {
                "stream watchdog: ${silenceSecs}s of silence on a live turn — " +
                    "re-subscribed ${state.taskId.takeLast(TASK_ID_TAIL)}"
            }
        }
        val mid = statusMessageId ?: return
        // THE STALE SEAL (22/11, the zombie's lesson): a live turn silent
        // past the stale horizon is a corpse — the fork's budget (96e600fc)
        // bounds the looping class at the source, THIS closes the frozen
        // card the stream left behind: one honest edit, the view resets,
        // and the birth gate above keeps the corpse quiet while it stays
        // silent. A turn that genuinely resumes re-lights silence and the
        // card is born again — the stop is honest, never final.
        if (barkable && silenceMs >= STALE_SEAL_MS) {
            sealStale(cfg, mid, state, silenceMs)
            return
        }
        // the hub replaces a watched turn with a new task's events: the old
        // status message would freeze with its last "thinking..." — a corpse
        // (measured 30/10: the owner watched a thinking tick while the app
        // was DOWN). Seal the old one honestly; the new turn births its own.
        if (statusTaskId != null && statusTaskId != state.taskId) {
            sealReplaced(cfg, mid)
            return
        }
        if (state.phase is TurnPhase.Done && !sealed) {
            seal(cfg, mid, state, now)
            return
        }
        drainFeed(cfg, state, now)
        val liveMid = statusMessageId ?: return // the swap's re-birth is throttled: the card returns next tick
        redrawCard(cfg, state, now, liveMid)
    }

    /** The task-switch corpse seal: the watched turn was replaced — the old card speaks once and dies. */
    private suspend fun sealReplaced(cfg: TgConfig, mid: Long) {
        telegram.editPlain(
            cfg,
            mid,
            "⛓️ turn replaced — this view belonged to another task; the new one has its own card.",
        )
        logger.info { "live view REPLACED: old taskId=$statusTaskId message_id=$mid" }
        statusMessageId = null
        statusTaskId = null
        lastText = ""
        sealed = false
        titleResolvedFor = null // the new task's card resolves its own title
        feedSeen = null // the new turn's transcript starts clean — history is never replayed
        resetPacing() // the pings' counter dies with the replaced turn
    }

    /**
     * THE STALE SEAL (22/11): the live turn went silent past
     * [STALE_SEAL_MS] — the card speaks the honest close ONCE and the view
     * resets. The fold is NOT touched (the turn is not Done — the card
     * never lies about that): the birth gate's stale arm keeps the corpse
     * from re-birthing while it stays silent, and a resumed turn's first
     * frame re-opens the gate — the card is born again, self-healing.
     */
    private suspend fun sealStale(cfg: TgConfig, mid: Long, state: TurnLive, silenceMs: Long) {
        val minutes = silenceMs / MS_PER_SEC / 60
        telegram.editPlain(
            cfg,
            mid,
            "🧊 turn silent for $minutes min — sealed for inactivity. " +
                "If it is still running in the app, /task re-attacks it and the card is born again.",
        )
        logger.info {
            "live view STALE-SEALED: taskId=${state.taskId} message_id=$mid — " +
                "${silenceMs / MS_PER_SEC}s without a frame; the corpse never rebirths while silent"
        }
        statusMessageId = null
        statusTaskId = null
        lastText = ""
        sealed = false
        titleResolvedFor = null
        feedSeen = null // a resumed turn's transcript starts clean — the lost window never replays
        resetPacing()
    }

    /**
     * THE CARD EDITS IN PLACE — THE CLOCK IS NOT AN EVENT (2/12): the render
     * ticks the elapsed seconds, so a plain text compare re-edited every 3 s
     * (20 writes/min) and the old timed reclaim re-birthed the card around
     * the clock — 928 births in one day, Telegram answered retry_after=30089.
     * A render now moves for a REAL frame ([TurnLive.lastEventAtMs]) or, at
     * most, one clock heartbeat a minute; the card NEVER deletes itself (the
     * delete+re-birth lives in the feed's swap, where the card must follow
     * the data). Under a 429 window the whole redraw skips — stale but
     * present, and the next tick re-draws when the window lifts.
     */
    // one guard per early exit (the clock gate, the window, the unchanged render)
    @Suppress("ReturnCount")
    private suspend fun redrawCard(cfg: TgConfig, state: TurnLive, now: Long, liveMid: Long) {
        val writes = cardWrites.current
        val eventChanged = state.lastEventAtMs != writes.lastRenderedEventAtMs
        val sinceEdit = writes.lastEditAtMs?.let { now - it } ?: Long.MAX_VALUE
        // a REAL frame edits at most every [CARD_MIN_EDIT_GAP_MS]; the clock
        // alone waits the heartbeat (2/12: 20 edits/min ate the whole budget)
        val due = if (eventChanged) sinceEdit >= CARD_MIN_EDIT_GAP_MS else sinceEdit >= CARD_CLOCK_HEARTBEAT_MS
        if (!due) return
        if (telegram.throttled()) return
        val text = LiveTurn.render(state, now, channelAlive(), verbs, giftsForCard(now))
        if (text == lastText) return // nothing visible changed: the card stays
        cardWrites.update { it.copy(lastEditAtMs = now) } // the attempt's stamp: a failure waits the heartbeat
        if (telegram.editPlain(cfg, liveMid, text, cardMarkup(state))) {
            lastText = text
            cardWrites.update { it.copy(lastRenderedEventAtMs = state.lastEventAtMs) }
        }
    }

    /**
     * The TRANSCRIPT FEED's drain: [TranscriptFeed]'s diff between the
     * seen pointer and this tick's state, spoken through the render lane.
     * The feed speaks FIRST and the card follows it down (the owner's
     * rule: «the thinking box must always be redrawn as the last
     * message of everything» [translated]) — but ONLY when the feed
     * actually spoke and the swap window ([RECLAIM_SPACING_MS]) is open,
     * and only after a LANDED delete: a refused delete (window/429) never
     * births a twin card. Between feeds the card edits in place; a quiet
     * turn never swaps. Back-pressure: a cooldown window skips the whole
     * drain WITHOUT advancing the seen pointer — the next tick re-speaks
     * the same diff when it lifts.
     */
    // one guard per early exit (silent level, throttle window) — the drain's own shape
    @Suppress("ReturnCount")
    private suspend fun drainFeed(cfg: TgConfig, state: TurnLive, now: Long) {
        val level = verbosity.current()
        if (level == FeedVerbosity.SUMMARY) {
            feedSeen = state // the level speaks nothing — but history stays history
            return
        }
        if (telegram.throttled()) return
        val feed = TranscriptFeed.messages(feedSeen, state, level, toolBox, verbs, pngShotOf)
        feedSeen = state
        if (feed.isEmpty()) return
        val mid = statusMessageId
        speakFeed(feed, state)
        // the swap needs a card, the window AND a LANDED delete — a refused
        // delete (window/429) never births a twin card
        val swapped = mid != null &&
            now - (lastBirthAtMs ?: 0L) >= RECLAIM_SPACING_MS &&
            telegram.delete(cfg, mid)
        if (swapped) {
            statusMessageId = null
            lastText = ""
            tryBirth(cfg, state, LiveTurn.render(state, now, channelAlive(), verbs, giftsForCard(now)))
        }
        logger.info {
            "transcript feed: ${feed.size} message(s) spoken " +
                "(card=${if (swapped) "reclaim" else if (mid != null) "kept" else "absent"})"
        }
    }

    /**
     * Speaks the feed's diff. PLAIN messages (no page, no CoT block, no
     * button) coalesce into as few sends as the reply cap allows — the
     * 2/12 flood law: a VERBOSE burst of one-liners was one send each,
     * and every send spends the chat's budget. Every INTERACTIVE message
     * keeps its own send and its own doors ([speakOne]).
     *
     * THE VIOLET VOICE (5/11, knob-gated): the CoT blocks travel as RICH
     * messages — the native expandable quote for the thinking (no custom
     * button, the client collapses/expands). The LLM's PROSE never rides
     * here (16/11: the feed is not the voice's channel — the seal's digest
     * speaks it). richVoice=false keeps the old shapes.
     */
    private suspend fun speakFeed(feed: List<FeedMessage>, state: TurnLive) {
        FeedBatch.runs(feed).forEach { run ->
            when (run) {
                is FeedBatch.Run.Plain -> FeedBatch.pack(run.texts).forEach { text -> speak(text, null) }
                is FeedBatch.Run.One -> speakOne(run.msg, state)
            }
        }
    }

    /**
     * Speaks ONE interactive feed message and REGISTERS it: a CoT block via
     * its registry, a tool output box BY FOLDING its birth (U5b — the fold
     * names the id, the send names the message). The collapsed header is all
     * the chat sees until the owner asks.
     */
    // one exit per message shape (box, close, block, missing block) — the feed's vocabulary
    @Suppress("ReturnCount")
    private suspend fun speakOne(msg: FeedMessage, state: TurnLive) {
        // a COLLAPSED tool output: the header speaks and the 📸 rows are
        // its ONLY buttons (the owner, 26/11: the outputs are images and
        // nothing that is not an image is shown). The words stay in the
        // registry — the image is the door to them.
        val pages = msg.pages
        if (pages != null) {
            speakBox(state, pages, boxDoors(msg)) { markup -> speakPlain(msg.text, markup) }
            return
        }
        // A WRITE/EDIT CLOSE: the diff speaks with its 📸 doors — the file
        // viewer went with every other non-PNG door
        if (msg.editPath != null) {
            val (markup, ids) = pngMarkup(msg, null)
            anchor(ids, speakPlain(msg.text, markup))
            return
        }
        val block = msg.block ?: run {
            val (markup, ids) = pngMarkup(msg, null)
            anchor(ids, speak(msg.text, markup))
            return
        }
        val text = when (block) {
            0 -> state.cotPending.takeIf { it.isNotBlank() }
            else -> state.cotBlocks.getOrNull(block - 1)
        } ?: return
        // the thinking: NATIVE expand/collapse (10.3's expandable quote)
        // — the custom toggle button retires with the rich client. The
        // block's number rides the header when the registry knows it.
        val thinking = RichVoice.thinkingBlocks(text, block.takeIf { it > 0 })
        if (richVoice && telegram.sendRich(config(), thinking) != null) {
            return
        }
        cotBlocks.speakCollapsed(
            number = if (block == 0) null else block,
            text = text,
            cp = PyText.cpLength(text),
            send = { markup -> speak(msg.text, markup) },
        )
    }

    /**
     * THE MESSAGE'S DOORS (the owner, 4/12): a DIFF earns TWO — the
     * side-by-side drawer and the unified view, the same hunk read two
     * ways; every other image message keeps its one door.
     */
    private fun pngDoors(msg: FeedMessage): List<Pair<String, Int>> {
        val registry = pngShots
        val shot = msg.png
        if (registry == null || shot == null) return emptyList()
        return if (shot.language == PngRender.DIFF) {
            listOf(
                Keyboards.PNG_SIDE_LABEL to registry.register(shot),
                Keyboards.PNG_UNIFIED_LABEL to registry.register(
                    shot.copy(language = PngRender.UNIFIED, title = msg.editPath),
                ),
            )
        } else {
            listOf(Keyboards.PNG_LABEL to registry.register(shot))
        }
    }

    /**
     * A box's TWO doors (the owner, 25/11): the INPUT command and the OUTPUT
     * it printed, each its own registered shot — two rows, two taps, and both
     * photos reply to the box.
     */
    private fun boxDoors(msg: FeedMessage): List<Pair<String, Int>> {
        val registry = pngShots ?: return emptyList()
        return buildList {
            msg.pngCommand?.let { add(Keyboards.PNG_COMMAND_LABEL to registry.register(it)) }
            msg.png?.let { add(Keyboards.PNG_OUTPUT_LABEL to registry.register(it)) }
        }
    }

    /**
     * The message's keyboard plus its 📸 rows, and the ids that opened them —
     * the caller binds every id to the message once the send lands
     * ([anchor]), so a photo replies to the box instead of sinking to the
     * bottom.
     */
    private fun pngMarkup(msg: FeedMessage, markup: JsonObject?): Pair<JsonObject?, List<Int>> {
        val doors = pngDoors(msg)
        if (doors.isEmpty()) return markup to emptyList()
        return Keyboards.withPngRows(markup, doors) to doors.map { it.second }
    }

    /** Binds every shot to the message that wears its button (no-op when either side is missing). */
    private fun anchor(pngIds: List<Int>, mid: Long?) {
        if (mid == null) return
        pngIds.forEach { id -> pngShots?.attach(id, mid) }
    }

    /**
     * Speaks ONE collapsed output box (U5b): the fold names the wire id —
     * turn-unique by construction (the task's hash base + the birth order,
     * so an old turn's button can never alias a new turn's box) — the send
     * flies, and the born fact (the message id included) folds. A send that
     * never flew folds NOTHING: there is no message to edit, the tap on it is
     * an honest miss.
     *
     * PNG DOORS ONLY (the owner, 26/11): the box wears the 📸 rows and nothing
     * else — no «View output», no pager. Its words stay registered for the image.
     */
    private suspend fun speakBox(
        state: TurnLive,
        pages: ToolOutputPages.Pages,
        doors: List<Pair<String, Int>>,
        send: suspend (markup: JsonObject?) -> Long?,
    ) {
        val base = state.taskId.hashCode() and BOX_ID_MASK
        val boxId = (hub.peek()?.boxes?.maxOfOrNull { it.boxId } ?: base) + 1
        val markup = Keyboards.withPngRows(null, doors)
        val mid = send(markup) ?: return
        // both photos reply to THIS box, never sinking to the bottom
        anchor(doors.map { (_, id) -> id }, mid)
        hub.boxBorn(
            state.taskId,
            boxId,
            pages.header,
            pages.pages,
            mid,
            pages.language,
            BoxLive.FOLDED,
        )
        logger.info {
            "box born: id=$boxId message_id=$mid pages=${pages.pages.size} " +
                "language=${pages.language} png=${doors.map { it.second }.ifEmpty { listOf("none") } }"
        }
    }

    /**
     * THE TAP (the owner's 2/11 refinement, verbatim): «the place for the
     * text to appear IS IN THE CoT BUTTON» [translated] — the collapsed block's
     * message expands IN PLACE with the block WHOLE; another tap folds it
     * back to the one-line header. MUTEXED with the tick (the registry is
     * the publisher's mutable state). The configured check rides here:
     * the registry's edit leg is the same cooldown-gated telegram.
     */
    override suspend fun toggle(registryId: Int): String? = tickMutex.withLock {
        val cfg = config()
        if (!cfg.configured) {
            "📡 No Telegram configured — there is no message to open."
        } else {
            cotBlocks.toggle(registryId)
        }
    }

    /**
     * THE RETIRED DOOR (the owner, 26/11: the outputs are images and nothing
     * that is not an image is shown): a tap on an old «View output» button
     * answers the honest words and edits NOTHING — the text pages are no
     * longer a door. An in-flight dispatch keeps the fold's own law.
     */
    override suspend fun open(registryId: Int, page: Int): String? = RETIRED_DOOR

    /**
     * The way back: the message folds to its one-line header with NO
     * keyboard — the box never regains a door it no longer has.
     */
    override suspend fun fold(registryId: Int): String? = tickMutex.withLock {
        val cfg = config()
        if (!cfg.configured) {
            "📡 No Telegram configured — there is no message to open."
        } else {
            val box = hub.box(registryId) ?: return@withLock BoxTaps.MISS
            val ok = telegram.editPlain(cfg, box.messageId, box.header, null)
            if (ok) hub.page(registryId, BoxLive.FOLDED)
            logger.info { "box tap: id=$registryId -> ${if (ok) "folded" else "fold BLOCKED (throttle)"}" }
            null
        }
    }

    /**
     * The seal: the turn's record, the transcript's REMAINDER (closes and
     * blocks folded after the last drain — a late attach's history, the
     * events between two ticks), the unsealed thought tail, then the
     * answer. SUMMARY keeps the old shape: the record edits the card in
     * place and only the answer speaks. Otherwise the card dies and the
     * record is born as the LAST message (the owner's rule holds to the
     * end); the remainder rides the outbox — the order holds even if a
     * window opens mid-loop. Back-pressure: with a remainder pending and
     * a cooldown window alive the seal WAITS (unsealed, retried next
     * tick) — the transcript loses nothing, the chat never floods.
     */
    private suspend fun seal(cfg: TgConfig, mid: Long, state: TurnLive, now: Long) {
        val level = verbosity.current()
        val feed = TranscriptFeed.messages(feedSeen, state, level, toolBox, verbs, pngShotOf) +
            if (level == FeedVerbosity.SUMMARY) emptyList() else TranscriptFeed.pendingFlush(state)
        if (feed.isNotEmpty() && telegram.throttled()) return
        sealed = true
        if (feed.isEmpty()) {
            telegram.editPlain(cfg, mid, LiveTurn.sealText(state, now))
        } else {
            telegram.delete(cfg, mid)
            speakFeed(feed, state)
            // the RECORD is important: it rides the commands lane with the
            // answer, never the render chat (2/12)
            speakImportant(LiveTurn.sealText(state, now), null)
        }
        val voice = finalTurn(state.taskId)?.takeIf { it.segments.isNotEmpty() }
            ?: TurnDigest.ofFold(state).takeIf { it.segments.isNotEmpty() }
        // THE VOICE'S LAST WORD (5/11; 16/11 THE DIGEST; 24/11 HTML): the
        // turn's prose seals ORGANIZED — [TurnDigest.pages] builds the steps
        // (each one labeled with the tool it followed, the conclusion marked
        // ✅) and packs them into pages of BLOCK_CP, ONE CLASSIC HTML message
        // per page (code fences declare a real language → long lines
        // SCROLL). THE CONTINUATION LAW: an oversized step chunks across
        // pages and the chunks concatenate to the whole — nothing is ever
        // dropped. NEVER LOST (11/11, same ladder): the snapshot's voice
        // first; when the snapshot cannot answer NOW, the fold's own
        // projection ([TurnDigest.ofFold]) speaks. A page that could not fly
        // (a cooldown window opened mid-seal) falls back to the parked speak
        // lane — the words arrive, even degraded.
        // richVoice=false keeps the escaped plain pages.
        voice?.let { v ->
            // THE CARBON DIGEST FIRST (3/12): ONE well-formed card — the
            // header, the steps labeled, the tables in boxes — instead of N
            // chat bubbles. A null answer (knob off, silicon/upload down)
            // keeps the HTML pages below: a dead renderer never costs the
            // turn its words. The 👍/👎 row rides the card's last page.
            val feedback = Keyboards.feedbackRow(state.taskId)
            val carbon = speakCarbon(CarbonText.digest(v, state.title), feedback)
            if (carbon == null) {
                val pages = TurnDigest.pages(v)
                pages.forEachIndexed { index, page ->
                    // the LAST page carries the owner's 👍/👎 row (audit: the
                    // first preference data) — one tap, no extra message.
                    // NO 📸 door here (the owner, 25/11): a digest is the
                    // turn's prose, and the button never belonged on it.
                    val markup = if (index == pages.lastIndex) feedback else null
                    val sent = if (richVoice) speakImportantPlain(TurnDigest.htmlOf(page), markup) else null
                    if (sent == null) speakImportant(PyText.esc(TurnDigest.pageText(page)), markup)
                }
            }
        }
        val answer = voice?.conclusion
        logger.info {
            "live view sealed: taskId=${state.taskId} reason=${(state.phase as TurnPhase.Done).stopReason} " +
                "thought=${state.thoughtChars} tools=${state.doneTools} answer=${answer?.length ?: 0} chars " +
                "steps=${voice?.segments?.size ?: 0} feed=${feed.size}"
        }
        sealTap(state, answer, now, answerSpoken = voice != null)
        // THE REGISTRY SURVIVES THE SEAL (the collapsed buttons keep
        // working after the turn ends — the owner reads the CoT calmly);
        // only the entry cap prunes it. The PIN dies only if THIS turn is
        // its card: the parent sealing must not steal a child's pin.
        hub.clear(state.taskId)
        orphanStore?.clear()
        statusMessageId = null
        statusTaskId = null
        feedSeen = null
        resetPacing() // the turn is spent — the pings' counter dies with it
    }

    /**
     * THE SEAL TAP's edge: one value ([SealFacts]) carrying the seal's
     * own truth, handed to the injected callback. The notification never
     * breaks the seal — the callback's failure is one log line and the
     * seal's cleanup (below) always runs (cancellation still passes).
     */
    @Suppress("TooGenericExceptionCaught") // the bus's tap invariant: no failure reaches the seal
    private suspend fun sealTap(state: TurnLive, answer: String?, now: Long, answerSpoken: Boolean) {
        try {
            onSeal(
                SealFacts(
                    taskId = state.taskId,
                    title = state.title,
                    stopReason = (state.phase as TurnPhase.Done).stopReason,
                    startedAtMs = state.startedAtMs,
                    sealedAtMs = now,
                    doneTools = state.doneTools,
                    failedTools = state.failedTools,
                    answer = answer,
                    answerSpoken = answerSpoken,
                    failed = state.typedError != null,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "seal notifications tap failed (${e::class.simpleName}) — the seal is unaffected" }
        }
    }

    /**
     * THE LIVE CARD'S OWN BUTTONS (🌙): one per running dispatch lane —
     * backgrounding is a per-command/tool/agent action, so the GENERAL
     * turn demote is never rendered (its `bgd:` tap survives only for
     * cards already on the phone). The birth and the edit-in-place both
     * carry the per-lane buttons while the turn runs; with no open lane
     * there is no keyboard at all. THE DEAD-TARGET LAW: a dead thing earns
     * no buttons — only Thinking/Writing show them (never Idle, never
     * Done), only OPEN lanes get a row (dispatchLanes is open by
     * definition) — and the seal's own null-markup edits take the keyboard
     * off the moment the turn ends (editMessageText without reply_markup
     * clears it).
     */
    private fun cardMarkup(state: TurnLive): JsonObject? =
        if (state.phase is TurnPhase.Thinking || state.phase is TurnPhase.Writing) {
            Keyboards.liveCard(state.taskId, dispatchLanes(state))
        } else {
            null
        }

    /**
     * A failed birth (cooldown window) must NOT retry every tick: the
     * 14:55 loop logged «born message_id=null» every 3s and would hammer
     * Telegram the moment the window lifted. Back off BIRTH_RETRY_TICKS
     * ticks between attempts, say it ONCE. Every birth (the first and
     * every re-draw) carries the card's REAL render — the process card,
     * from its very first message.
     */
    private suspend fun tryBirth(cfg: TgConfig, state: TurnLive, text: String) {
        // THE BIRTH SPACING (measured 4/11): a channel flap re-births the SAME
        // task's card on EVERY reconnect — 18 births in one minute is a
        // Telegram flood waiting for the next penalty. A re-birth of the SAME
        // task waits out the spacing (the card returns next tick); a genuine
        // task SWITCH never waits (that birth is the never-silence law). The
        // blocked-birth cooldown rides the same gate.
        val now = clock()
        val lastSameTaskBirth = lastBirthAtMs?.takeIf { lastBirthTaskId == state.taskId }
        // M2: a FAILED birth's cooldown belongs to ITS task — a blocked card
        // of task A must never delay task B's birth (the switch is the
        // never-silence law; the old global cooldown added 30 s to it).
        val cooldownBlocks = birthCooldownTicks > 0 && birthCooldownTaskId == state.taskId
        val spaced = cooldownBlocks ||
            (lastSameTaskBirth != null && now - lastSameTaskBirth < BIRTH_SPACING_MS)
        if (spaced) {
            if (birthCooldownTicks > 0) birthCooldownTicks -= 1
            return
        }
        val born = telegram.birthClassic(cfg, text, cardMarkup(state))
        if (born == null) {
            if (!birthFailLogged) {
                logger.warn {
                    "live view birth BLOCKED (cooldown/config) — retrying every ~$BIRTH_RETRY_TICKS ticks"
                }
                birthFailLogged = true
            }
            birthCooldownTicks = BIRTH_RETRY_TICKS
            birthCooldownTaskId = state.taskId
            return
        }
        statusMessageId = born
        birthFailLogged = false
        sealed = false
        statusTaskId = state.taskId
        lastText = text
        lastBirthAtMs = now
        lastBirthTaskId = state.taskId
        // the birth IS a landed write of THIS frame — the clock's baseline
        cardWrites.update { it.copy(lastEditAtMs = now, lastRenderedEventAtMs = state.lastEventAtMs) }
        orphanStore?.save(born, state.taskId) // the boot seal's pointer
        logger.info { "live view born: taskId=${state.taskId} message_id=$statusMessageId" }
    }

    /** The never-silence Process — the edit cadence is schedule algebra... plus the tap's nudge (M2). */
    fun asProcess(every: Duration = EDIT_CADENCE, onHeartbeat: () -> Unit = {}): Process<Unit> =
        Kap {
            tick()
            hub.awaitBeat(every) // a tap's requestTick wakes this loop NOW
        }
            .repeat(Schedule.immediate())
            .process(
                name = ProcessName("live-view"),
                restart = RestartPolicy.exponential(base = RestartDelay(1.seconds), max = MaxDelay(15.seconds)),
                heartbeatEvery = HeartbeatInterval(30.seconds),
                onHeartbeat = onHeartbeat,
                onRestart = { attempt, error, delay ->
                    logger.warn(error) { "live view tick failed — restart ${attempt.value} in ${delay.value}" }
                },
            )

    /**
     * THE PROGRESS PINGS' Process (v2 §4) — the 5s cadence is schedule
     * algebra, same idiom as [asProcess], started next to it in Main.
     * The pacing state lives HERE (the fold stays pure).
     */
    fun pingProcess(onHeartbeat: () -> Unit = {}): Process<Unit> =
        Kap { pingTick() }
            .repeat(Schedule.spaced(Delay(PING_CADENCE)))
            .process(
                name = ProcessName("live-view-pings"),
                restart = RestartPolicy.exponential(base = RestartDelay(1.seconds), max = MaxDelay(15.seconds)),
                heartbeatEvery = HeartbeatInterval(30.seconds),
                onHeartbeat = onHeartbeat,
                onRestart = { attempt, error, delay ->
                    logger.warn(error) { "live view ping failed — restart ${attempt.value} in ${delay.value}" }
                },
            )

    // ---- the 5s pings (v2 §4) ---------------------------------------------------

    /** The pings' pacing state — PUBLISHER state, the fold stays pure. */
    private var pingCounter = 0
    private var pingActionKey: String? = null
    private var pingLastThoughtChars = -1
    private var pingLastEditKey: String? = null

    /** One pass of the 5s cadence. MUTEXED with the tick (shared cells). */
    suspend fun pingTick() = tickMutex.withLock { pingTickLocked() }

    // one guard per silence/skip verdict — the ping's own honesty ladder
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private suspend fun pingTickLocked() {
        val cfg = config()
        if (!cfg.configured) return
        val state = hub.peek() ?: return
        val now = clock()
        // THE RESETS (v2 §4): the action's counter dies on Done and on task
        // switch — a new action's pings count from 1 again
        if (state.phase is TurnPhase.Done || (statusTaskId != null && statusTaskId != state.taskId)) resetPacing()
        if (state.phase is TurnPhase.Done) return
        // THE LIVE LAW: pings speak only a genuinely live turn — the same
        // conditions the card's frozen clock reads, never a frozen turn
        if (!channelAlive() || state.typedError != null || state.apiRetry != null) return
        val silence = now - (state.lastEventAtMs ?: now)
        if (silence >= LiveTurn.STALE_SOFT_MS) return // frozen — silence is data
        // FLOOD SAFETY (the standing law): a ping is a NEW message — the 5 s
        // tick was 12/min on its own, so a ping actually SPEAKS at most once
        // a minute ([PING_MIN_GAP_MS]); the card already carries the rest.
        if (telegram.throttled()) return
        when (val phase = state.phase) {
            is TurnPhase.Thinking -> {
                // CoT streaming (fresh per §2): the deltas are flowing NOW.
                // No new chars since the last ping = silence is data — skip.
                val fresh = state.lastThoughtAtMs != null && now - state.lastThoughtAtMs < LiveTurn.COT_QUIET_MS
                if (!fresh || state.thoughtChars == pingLastThoughtChars) return
                val lastPing = cardWrites.current.lastPingAtMs
                if (lastPing != null && now - lastPing < PING_MIN_GAP_MS) return
                if (pingActionKey != PING_THINKING) resetPacing(PING_THINKING)
                pingCounter += 1
                pingLastThoughtChars = state.thoughtChars
                val text = "🧠 thinking ${LiveTurn.fmtKDecimal(state.thoughtChars.toLong())}"
                cardWrites.update { it.copy(lastPingAtMs = now) }
                speak(text, null)
                logger.info { "progress ping #$pingCounter: $text (taskId=${state.taskId.takeLast(TASK_ID_TAIL)})" }
            }

            is TurnPhase.Writing -> {
                val lane = phase.toolId?.let { id -> state.tools.firstOrNull { it.toolId == id } }
                // Edit streaming only (a live +A/−R): bash and the answer
                // stream NO pings — the card already carries them
                val diff = lane?.takeIf { it.name in WRITE_EDIT_TOOLS && (it.added != null || it.removed != null) }
                if (diff == null) return
                val basename = (diff.input?.str("file_path") ?: diff.input?.str("path") ?: diff.name)
                    .substringAfterLast('/')
                // THE FILE'S RUNNING TOTAL (the owner's 5/11 ladder: +21 →
                // +55 → +94 is the SAME file accumulating across its edits —
                // every lane this turn touched that file counts, open and
                // sealed alike; the single lane's diff alone is a rung, not
                // the ladder)
                val totals = state.tools
                    .filter { it.name in WRITE_EDIT_TOOLS }
                    .filter { toolBasename(it) == basename }
                    .fold(0 to 0) { acc, t -> acc.first + (t.added ?: 0) to acc.second + (t.removed ?: 0) }
                val editKey = "$basename +${totals.first} −${totals.second}"
                if (pingActionKey != diff.toolId) resetPacing(diff.toolId)
                if (editKey == pingLastEditKey) return // the counts did not change
                val lastPing = cardWrites.current.lastPingAtMs
                if (lastPing != null && now - lastPing < PING_MIN_GAP_MS) return
                pingCounter += 1
                pingLastEditKey = editKey
                val text = "✏️ Editing file $basename +${totals.first} −${totals.second}"
                cardWrites.update { it.copy(lastPingAtMs = now) }
                speak(text, null)
                logger.info { "progress ping #$pingCounter: $text (taskId=${state.taskId.takeLast(TASK_ID_TAIL)})" }
            }

            is TurnPhase.Done, TurnPhase.Idle -> return
        }
    }

    /** A write/edit lane's file basename — the ladder's grouping key. */
    private fun toolBasename(lane: ToolLive): String =
        (lane.input?.str("file_path") ?: lane.input?.str("path") ?: lane.name).substringAfterLast('/')

    /** The pacing's reset — the whole cell set when the action changes. */
    private fun resetPacing(actionKey: String? = null) {
        pingActionKey = actionKey
        pingCounter = 0
        pingLastThoughtChars = -1
        pingLastEditKey = null
    }

    private var birthCooldownTicks = 0
    private var birthCooldownTaskId: String? = null
    private var birthFailLogged = false
    private var lastBirthAtMs: Long? = null
    private var lastBirthTaskId: String? = null
    private val tickMutex = Mutex()

    private companion object {
        val EDIT_CADENCE = 3.seconds

        /** What an old text door answers now: the outputs are images (26/11). */
        const val RETIRED_DOOR =
            "📭 That button no longer exists: the output goes in the image — tap the box's 📸."

        /** The progress pings' cadence (v2 §4) — one ping per 5s per turn, max. */
        val PING_CADENCE = 5.seconds

        /** The Thinking phase's action identity (the pings' counter key). */
        private const val PING_THINKING = "thinking"

        /** Two births never ride closer than this (the flap's flood guard). */
        const val BIRTH_SPACING_MS = 30_000L

        /**
         * THE FEED'S SWAP (2/12): the card follows the data down at most
         * once a minute, and only when the feed actually spoke — the old
         * 30 s window re-birthed the card around the clock (928 in a day)
         * even with nothing to say.
         */
        const val RECLAIM_SPACING_MS = 60_000L

        /**
         * The card's real-frame floor (2/12): 6 s leaves the rest of the
         * chat's budget to the feed — the 3 s tick alone was 20 edits/min.
         */
        const val CARD_MIN_EDIT_GAP_MS = 6_000L

        /**
         * The card's clock heartbeat (2/12): with no real frame, the elapsed
         * seconds may move the render at most once a minute — the bare 3 s
         * tick was 20 writes/min against a ~20/min chat line.
         */
        const val CARD_CLOCK_HEARTBEAT_MS = 60_000L

        /** A progress ping is a NEW message: one a minute, max (the 5 s tick was 12/min). */
        const val PING_MIN_GAP_MS = 60_000L

        /** A blocked birth retries every ~30s (10 ticks × 3s), not every tick. */
        const val BIRTH_RETRY_TICKS = 10

        /** The silence that counts as the fork's dead bus, not a quiet model. */
        const val STREAM_WATCHDOG_SILENCE_MS = 60_000L
        const val MS_PER_SEC = 1000L
        const val TASK_ID_TAIL = 8

        /** The prize cache: one read per 5 min; a line older than 15 min goes silent. */
        const val GIFTS_REFRESH_MS = 300_000L
        const val GIFTS_STALE_MS = 900_000L

        /** The box id's mask — the task's hash, kept non-negative for the wire. */
        private const val BOX_ID_MASK = 0x7FFFFFFF
    }
}
