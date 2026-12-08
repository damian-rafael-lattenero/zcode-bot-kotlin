package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * B3b's LIVE VIEW — HONEST, PURE. The owner's two hard rules (29/10):
 *
 * A. «the thinking card shown now is fake … I want it to be real,
 *    not a decorative card» [translated] — every live state derives from REAL
 *    channel events with a staleness watchdog: generic Thinking is only
 *    valid WHILE thought chunks keep arriving; 20s of silence degrades
 *    honestly («(30s without events)»); a socket drop renders the RECONNECT
 *    state, never a fake ongoing turn; a typed error frame resolves the
 *    turn with its error visible (quota exhaustion is a pill, not a
 *    hanging spinner). Silence is data.
 *
 * B. «each thinking must be distinct: the general thinking, the thinking
 *    per read, per write, and for every action zcode has — mcps, shell
 *    etc.» [translated] — the phase is keyed by what is ACTUALLY happening, each with
 *    its own verb (🧠 general thought, 📖 reading, ✏️ writing/editing,
 *    ⚡ shell, 🔌 mcp …) via the injected [ToolVerbifier] — the wiring
 *    passes the SPECTATOR's classification map, never a duplicate.
 *
 * The reducer and the render stay pure (`now`, the verbifier and the
 * line differ are injected); the socket, the clock and Telegram are
 * effects elsewhere ([LivePublisher] ticks, [ChannelClient] feeds).
 */
sealed interface TurnPhase {
    data object Idle : TurnPhase

    data class Thinking(val chars: Int, val sinceMs: Long) : TurnPhase

    /**
     * A tool's input streams (lines grow) or the answer itself is being
     * written (tool == null). [toolId] finds the lane at render time for
     * the verb + detail; [tool] stays the NAME (logs, /status).
     */
    data class Writing(
        val tool: String?,
        val toolId: String?,
        val lines: Int,
        val rawChars: Int,
        val sinceMs: Long,
    ) : TurnPhase

    data class Done(val stopReason: String, val atMs: Long) : TurnPhase
}

    /** One tool call in flight — the spec's §3.3 table, one lane per toolId. */
    data class ToolLive(
        val toolId: String,
        val name: String,
        val title: String? = null,
        val parentToolUseId: String? = null,
        /**
         * A dispatch lane's launch ACK (Agent/Task tools): the child's
         * agentId — the fork's additive field; the session store's
         * `sess_subagent_<agentId>` convention turns it into the address
         * the sa: attach subscribes to.
         */
        val subagentAgentId: String? = null,
        val openedAtMs: Long,
    val lines: Int = 0,
    val rawChars: Int = 0,
    val input: JsonObject? = null,
    /** null = open; completed/failed/denied/stopped close the lane. */
    val status: String? = null,
    /** The MCP flag (pluginMetadata.component == "mcp" or an mcp__ name) — the 🔌 verb. */
    val isMcp: Boolean = false,
    /**
     * The edit's +N/−M — LIVE while the input streams (the differ runs per
     * delta on the growing old/new pair); the final close keeps the
     * authoritative verdict (the same differ on the complete input).
     */
    val added: Int? = null,
    val removed: Int? = null,
    /**
     * The tool's output at close, in lines. The fork streams NO live tool
     * output (the adapter's projection carries `content` only on the result
     * tool_call_update — zcodeTaskServiceAdapter's mapToolUpdated), so the
     * output lands HERE, counted once, never faked as live.
     */
    val outputLines: Int? = null,
    /**
     * The tool's output at close, VERBATIM (the result update's `content`
     * string). The transcript feed carries the real thing — a Bash's
     * output lines, a failed tool's error text; the count above is for the
     * card's stamp. Null = no string content arrived (a structured payload
     * invents nothing).
     */
    val output: String? = null,
    /** The lane's last real event — the frozen lane's clock derives from it. */
    val lastUpdateAtMs: Long? = null,
) {
    /** The moment the lane last moved — openedAtMs when nothing touched it since. */
    val touchedAtMs: Long get() = lastUpdateAtMs ?: openedAtMs
}

/**
 * The shell family, ONE source (the card's bash block, the feed's collapse,
 * the pager's fence all read it) — the same names the spectator's ToolBox
 * classifies SHELL.
 */
internal val SHELL_TOOLS = setOf("Bash", "Shell")

/**
 * The file-writing family (the card's edit NOW line, the edit pings): the
 * spectator's EDIT + WRITE tables — the live +N/−M folds for the EDIT
 * half; a bare Write (no old side) honestly shows no counts.
 */
internal val WRITE_EDIT_TOOLS = setOf("Edit", "MultiEdit", "Replace", "Write", "Create", "New")

/** A write/edit lane's file path — the [📄 full file] door's key (the owner, 5/11). */
internal fun ToolLive.editFilePath(): String? =
    takeIf { name in WRITE_EDIT_TOOLS && input != null }?.let { lane ->
        listOf("file_path", "path").firstNotNullOfOrNull { k -> lane.input?.str(k)?.takeIf { it.isNotEmpty() } }
    }

/**
 * THE TOOL'S PHONE NAME (the owner, 24/11): the fork's "Bash" (and "Shell")
 * tool runs NUSHELL on this fleet — the card and the boxes say so. Every
 * other tool keeps its real name.
 */
fun toolLabel(name: String): String = if (name in SHELL_TOOLS) "Nushell" else name

/**
 * The fork's TYPED terminal error (ZCodeTaskError: error, code?, detail?,
 * attribution?{source, reason, statusCode, providerErrorCode, retryable}) —
 * surfaced as its own pill, the honest end of a dead turn.
 */
data class TypedErrorPill(
    val error: String,
    val code: String? = null,
    val detail: String? = null,
    val source: String? = null,
    val statusCode: Int? = null,
    val providerErrorCode: String? = null,
    val retryable: Boolean? = null,
) {
    /** The quota family — the owner's exact scenario: tokens ran out mid-turn. */
    val isQuota: Boolean get() = QUOTA_MARKERS.any { m ->
        m in (code ?: "").lowercase() || m in (detail ?: "").lowercase() || m in (providerErrorCode ?: "").lowercase()
    }

    /** One honest line: the words, the code, the status — nothing invented. */
    fun line(): String = buildString {
        append(PyText.esc(error))
        code?.let { append(" · <code>${PyText.esc(it)}</code>") }
        statusCode?.let { append(" · HTTP $it") }
        providerErrorCode?.let { append(" · ${PyText.esc(it)}") }
        source?.let { append(" · ${PyText.esc(it)}") }
    }

    private companion object {
        val QUOTA_MARKERS = listOf("quota", "credit", "insufficient", "usage_cap", "exhaust")
    }
}

/** A permission/elicitation the turn is blocked on (the 🔐/❓ of the MVP). */
data class InteractionPending(val kind: String, val title: String?) {
    val emoji: String get() = if (kind == "permission") "🔐" else "❓"
}

/**
 * One COLLAPSED tool output's fold state (U5b): the pager's whole world as
 * immutable values — what the folded button knows (the header, the numbered
 * pages), the Telegram message it lives on, and WHICH page is showing. The
 * old registry's vars (its entries and per-box index) retired into here:
 * the taps render FROM the fold and the fold mirrors what the message shows.
 */
data class BoxLive(
    /**
     * The wire id (`bp:<id>:<page>`): turn-unique by construction — the
     * task's hash base + the birth order — so an old turn's button can
     * never alias a new turn's box (the old registry's global seq, without
     * the var).
     */
    val boxId: Int,
    /** The always-visible collapsed header — the fold-back's render. */
    val header: String,
    /** The numbered pages (ToolOutputPages.pages), born once, read-only. */
    val pages: List<String>,
    /** The Telegram message the box lives on — the tap's edit target. */
    val messageId: Long,
    /** The page the message shows: [FOLDED] = the header + its one button. */
    val page: Int = FOLDED,
    /**
     * The pages' fence language (v2 §5): `bash` for a shell's output — the
     * tap's render wraps the numbered body in the bash code block; null =
     * the plain `<pre>`. Carried by the fold: the tap renders FROM here.
     */
    val language: String? = null,
) {
    companion object {
        /** The folded mark: the message shows its header, no page open. */
        const val FOLDED = -1
    }
}

/**
 * ONE CHILD'S LIVE WINDOWS (12/11): what the routed child stream has said
 * SO FAR — the thinking tail and the answer tail, each capped at
 * [LiveTurn.CHILD_TAIL_CP] code points (a card-sized glance, never the
 * whole narration — the child's report travels at its dispatch close, born
 * open). The counters are REAL emitted chars; the stamps feed the row's
 * freshness. Pure values, like everything the fold holds.
 */
data class ChildLive(
    val cotChars: Int = 0,
    val cotTail: String = "",
    val answerChars: Int = 0,
    val answerTail: String = "",
    /** The last routed delta's REAL moment — the row's freshness anchor. */
    val lastDeltaAtMs: Long = 0,
) {
    /** The words the owner reads first: the answer once it started, the thinking before. */
    val liveTail: String get() = if (answerChars > 0) answerTail else cotTail
}

/** The whole visible turn, one immutable value per event. */
data class TurnLive(
    val taskId: String,
    val title: String,
    val startedAtMs: Long? = null,
    val phase: TurnPhase = TurnPhase.Idle,
    val thoughtChars: Int = 0,
    val answerChars: Int = 0,
    /** The live CoT tail (capped at [LiveTurn.COT_TAIL_CP] code points, Python's narration cap). */
    val cotTail: String = "",
    /**
     * The ANSWER'S live tail (capped at [LiveTurn.ANSWER_TAIL_CP]): the
     * words the turn is writing, rendered in the card exactly as Python's
     * `_live_box_body` did — the owner reads the answer AS IT STREAMS,
     * not only its character count.
     */
    val answerTail: String = "",
    /**
     * The SEALED CoT blocks (Python's CotSealer boxes, reasoning.py): one
     * per [LiveTurn.COT_BLOCK_TARGET_CP] code points of REAL streamed
     * thinking, sealed at sentence ends ([RenderFold.cotSealCut]). The
     * full accumulation lives here; a block's text is never
     * summarized, never invented. Each block travels as its own COLLAPSED
     * Telegram message (header + button — the owner decides whether to
     * read it, 2/11: «I decide whether I read them or not once the 3k
     * button filled up» [translated]); the card carries the COUNT only.
     */
    val cotBlocks: List<String> = emptyList(),
    /** The block currently filling: seals into [cotBlocks] at the cap. */
    val cotPending: String = "",
    val tools: List<ToolLive> = emptyList(),
    /**
     * THE COLLAPSED OUTPUT BOXES, FOLD STATE (U5b): every collapsed box
     * message the feed spoke this turn, birth-ordered, capped (the reducer
     * keeps the newest [RenderFold.BOX_CAP]). The +N/−M and the output
     * lines ride the lanes above (the SEQUENCE_LINE_DIFFER port's verdict,
     * U5a); the numbered pages and the open page ride HERE.
     */
    val boxes: List<BoxLive> = emptyList(),
    /**
     * THE CHILD WINDOWS (12/11): a routed child-session delta — the
     * AUTO-SUBSCRIBED child's own stream, keyed by the dispatch lane's
     * toolId. The fork never mirrors child text deltas onto the parent
     * (the mirror whitelist is tools + permissions only), so the words
     * ride the separate topic the launch ACK invites the bot to subscribe
     * ([ChannelFrames.subagentSessionId]); the hub's routing anchors each
     * frame to the open lane that owns the child. The old char counter
     * (`subagentThought`) folded events that never existed on the wire.
     */
    val subagentLanes: Map<String, ChildLive> = emptyMap(),
    /**
     * The lane this card is SCOPED to (a sa: attach — subagent implements
     * task: the identical card, fed only that lane's stream plus its root
     * tool's lifecycle). Null = the whole task's stream.
     */
    val watchedLane: String? = null,
    val doneTools: Int = 0,
    val failedTools: Int = 0,
    val interaction: InteractionPending? = null,
    /**
     * The last MAIN-AGENT thought's real moment (v2 §2): the «generating CoT
     * vs processing…» split's anchor. Subagent lanes never touch it (their
     * narration is the 🤖 row, not the card's thinking state); a replayed
     * chunk never refreshes it (the replay guard returns state whole).
     */
    val lastThoughtAtMs: Long? = null,
    /** The fork's own retry pill (session_info_update.apiRetry / task_network_debug_status). */
    val apiRetry: ApiRetryPill? = null,
    /** The fork's typed terminal error — the honest seal of a dead turn. */
    val typedError: TypedErrorPill? = null,
    val lastSeq: Long? = null,
    val lastEventAtMs: Long? = null,
    val usageTokens: Long? = null,
    /**
     * THE CARD'S AGE, FOLD-REDUCED (U5a, the design's law 2): the staleness
     * tick's verdict — `tickNow - lastEventAtMs` — carried in the state
     * instead of computed at the edges. The [Tick] event moves NOTHING the
     * frames own: the ticker proves nothing about the model.
     */
    val staleMs: Long? = null,
    /**
     * THE ATTACH'S AWAIT (measured 5/11: «total radio silence» [translated]): a
     * SwitchTask attach to an IDLE session (a stored child whose turn is
     * over) never receives a frame — without this flag the publisher
     * refused to birth an Idle card and the owner stared at NOTHING. The
     * fold seeds it on the attach and the first task_run_started clears
     * it (the awaited turn began). The card births with the honest line:
     * attached, no turn running, the card returns when one starts.
     */
    val attachAwaited: Boolean = false,
    /**
     * THE VOICE'S SEGMENTS (5/11): the LLM's mid-turn prose accumulates in
     * [prosePending] while it streams (the card's live tail still shows it
     * as always) and at every boundary — a tool opens or closes, the turn
     * seals — [flushProse] spends it into [proseSpent]: the feed speaks
     * each segment as ONE violet rich message, in order. Bounded at both
     * ends (segments' count, each segment's length).
     */
    val prosePending: String = "",
    val proseSpent: List<String> = emptyList(),
    /**
     * THE COT BLOCKS' CONTENT KEYS (11/11): a SHA-256 per sealed block (the
     * sentence seals AND the boundary-sealed tails) — the twin of
     * [proseKeys]. A re-stated burst re-fills the pending with
     * already-spoken thought; it would seal a TWIN block and the feed
     * would speak it again (the owner read the first sentence twice). The
     * key says spoken: the block is skipped, the pending drains either
     * way. The keys survive the window re-baselines ON PURPOSE — they are
     * the memory the windows lack.
     */
    val cotKeys: Set<String> = emptySet(),
    /**
     * THE SPENT PROSE'S CONTENT KEYS (11/11): a SHA-256 per spent segment —
     * the replay gate of [RenderFold.flushProse]. A re-stated burst (the
     * fork's subscribe reburst after a [RenderEvent.Resync] or
     * [RenderEvent.StreamRebase] re-flushes the same streamed prose)
     * computes a key the state already holds: the flush is a no-op, the
     * feed's positional diff never sees a new segment, the voice never
     * re-speaks. The keys survive the window re-baselines ON PURPOSE — they
     * are the memory the windows lack.
     */
    val proseKeys: Set<String> = emptySet(),
    /**
     * THE SEAL'S OWN COPY (11/11): the pending prose rides the [Sealed]
     * frame HERE instead of the spent list — the seal OWNS the answer (one
     * violet message, the snapshot's full text) and this copy is the
     * never-lost fallback for the seal moment the snapshot cannot answer.
     * It never touches [proseSpent]: the feed's diff never sees it, the
     * conclusion reaches the owner exactly once.
     */
    val answerAtSeal: String? = null,
) {
    companion object {
        /**
         * THE FOLD'S SEED — `RenderState.empty` (docs/u5-render-design.md,
         * law 2): the unborn turn, named by the first frame. The reducer's
         * task-switch law treats any state whose taskId is not the event's
         * as unborn, so the seed flows through the same branch.
         */
        val empty: TurnLive = TurnLive(taskId = "", title = "")
    }
}

/**
 * One tool's live verb — the distinct-per-action contract. The channel
 * module ships [ToolVerbs.MINIMAL]; the daemon injects the SPECTATOR's
 * classification map (READ/WRITE/EDIT families + the file-path reader).
 */
data class ToolVerb(val emoji: String, val verb: String, val detail: String = "") {
    /** The phase/lane line's head: "⚡ shell" / "📖 reading" / "🔌 mcp". */
    fun head(): String = "$emoji <b>${PyText.esc(verb)}</b>"
}

fun interface ToolVerbifier {
    fun of(name: String, input: JsonObject?, isMcp: Boolean): ToolVerb
}

/** The fallback classifier (tests, unwired daemons) — MCP-aware, tool-honest. */
object ToolVerbs {
    val MINIMAL: ToolVerbifier = ToolVerbifier { name, _, isMcp ->
        when {
            isMcp || name.startsWith("mcp__") ->
                ToolVerb(emoji = "🔌", verb = "mcp", detail = name.substringAfter("mcp__", name))

            else -> ToolVerb(emoji = "🔧", verb = name)
        }
    }
}

/**
 * The edit's +N/−M: old vs new text → (added, removed) lines. The daemon
 * injects the SequenceMatcher port (byte-exact); the default is the
 * honest prefix/suffix approximation.
 */
fun interface LineDiffer {
    fun of(oldText: String, newText: String): Pair<Int, Int>
}

/** The unwired default: strip the common prefix/suffix, count both sides. */
object SimpleLineDiffer : LineDiffer {
    override fun of(oldText: String, newText: String): Pair<Int, Int> {
        val a = oldText.lines()
        val b = newText.lines()
        // the common head as a fold over the paired lines, then the common tail
        // over the remainders (the two windows never overlap: head ≤ min size)
        val head = a.zip(b).takeWhile { (x, y) -> x == y }.size
        val tail = a.subList(head, a.size).asReversed()
            .zip(b.subList(head, b.size).asReversed())
            .takeWhile { (x, y) -> x == y }
            .size
        return (b.size - head - tail) to (a.size - head - tail)
    }
}

/** The projection of one ZCodeStreamEvent — what the reducer reads out of the raw JSON. */
@Suppress("TooManyFunctions") // one reader per field of the union — the projection shape
internal object StreamEvents {
    const val RUN_STARTED = "task_run_started"
    const val THOUGHT = "agent_thought_chunk"
    const val MESSAGE = "agent_message_chunk"
    const val TOOL_CALL = "tool_call"
    const val TOOL_UPDATE = "tool_call_update"
    const val COMPLETE = "task_complete"
    const val ERROR = "task_error"
    const val PERMISSION = "permission_request"
    const val ELICITATION = "elicitation_request"
    const val PERMISSION_RESPONSE = "permission_response"
    const val ELICITATION_RESPONSE = "elicitation_response"
    const val SESSION_INFO = "session_info_update"
    const val NETWORK_DEBUG = "task_network_debug_status"
    const val STATE_UPDATED = "state.updated"

    fun type(event: JsonObject): String? = event.str("type")

    fun parentToolUseId(event: JsonObject): String? =
        (event["parentToolUseId"] as? JsonPrimitive)?.content?.takeIf { it != "null" && it.isNotEmpty() }

    /** The dispatch lane's launch ACK (the fork's additive field) — the lane→session link. */
    fun subagentAgentId(event: JsonObject): String? = event.str("subagentAgentId")

    fun content(event: JsonObject): String = (event["content"] as? JsonPrimitive)?.content ?: ""

    fun toolId(event: JsonObject): String? = event.str("toolId")

    fun toolName(event: JsonObject, tool: ToolLive?): String =
        event.str("toolName") ?: tool?.name ?: "tool"

    fun title(event: JsonObject): String? = event.str("title")

    fun status(event: JsonObject): String? = event.str("status")

    /**
     * task_run_started's payload clock — zcode's OWN start stamp, epoch ms
     * (v2 §1). The frame's `at` is the DELIVERY clock (the daemon's
     * `at: now()`); after a recovery burst it can be minutes late. 0/null =
     * absent (the delivery clock keeps its fallback).
     */
    fun startedAt(event: JsonObject): Long = event.long("startedAt") ?: 0L

    /**
     * THE RETRY'S HERALD (11/11): a `state.updated` carrying the apiRetry
     * pill SET — ANY reason — means the request is being RETRIED: the
     * adapter's 2^n schedule, the core's stream recovery, the usage-limit
     * wait. The re-opened request RE-GENERATES the streamed content from
     * its start, and the re-generated deltas doubled the answer's first
     * word and the CoT's first sentence (the owner read both, twice — the
     * screenshots «NoNo …» and «JarJar …»). The windows must die at the
     * herald — the re-generated stream rebuilds them. The pill's CLEAR
     * (apiRetry null: the first valid progress after recovery) folds as the
     * additive frame — the windows hold live content then. Defensive reads:
     * the patch may ride `patch.control` or bare `control` depending on the
     * delta's shape.
     */
    fun hasRetryScheduled(event: JsonObject): Boolean {
        val apiRetry = event.obj("patch")?.obj("control")?.obj("apiRetry")
            ?: event.obj("control")?.obj("apiRetry")
            ?: return false
        return true
    }

    fun input(event: JsonObject): JsonObject? = event.obj("input")

    /** pluginMetadata.component == "mcp" — the fork's own MCP marker. */
    fun isMcp(event: JsonObject, name: String): Boolean =
        event.obj("pluginMetadata")?.str("component") == "mcp" || name.startsWith("mcp__")

    /**
     * The tool's OUTPUT at close, in lines, from the result update's
     * `content`. Only string content counts — a structured payload's
     * compact JSON would be one meaningless line, so the lane invents no
     * count for it (the close boxes render the real thing).
     */
    fun outputLines(event: JsonObject): Int? {
        val content = event["content"] as? JsonPrimitive ?: return null
        return if (content.isString) lineCount(content.content) else null
    }

    /**
     * The tool's OUTPUT at close, VERBATIM — the same string `content`
     * [outputLines] counts, uncut (the feed's honest payload; the
     * renderer caps it under the message law). Null for structured
     * payloads and empty strings (nothing real to carry).
     */
    fun outputText(event: JsonObject): String? {
        val content = event["content"] as? JsonPrimitive ?: return null
        return content.content.takeIf { it.isNotEmpty() }
    }

    /** raw.streamingRawInputLength — the chars the model actually emitted for the input. */
    fun streamingRawInputLength(event: JsonObject): Int? =
        event.obj("raw")?.int("streamingRawInputLength")

    fun stopReason(event: JsonObject): String = event.str("stopReason") ?: "unknown"

    fun errorText(event: JsonObject): String = event.str("error") ?: "task error"

    fun usageTokens(event: JsonObject): Long? {
        val usage = event.obj("usage") ?: return null
        return (usage.long("totalTokens") ?: usage.long("inputTokens") ?: 0L) +
            (usage.long("outputTokens") ?: 0L)
    }

    /** task_error's typed fields → the pill (attribution is the fork's own typing). */
    fun typedErrorOf(event: JsonObject): TypedErrorPill {
        val attr = event.obj("attribution")
        return TypedErrorPill(
            error = errorText(event),
            code = event.str("code"),
            detail = event.str("detail"),
            source = attr?.str("source"),
            statusCode = attr?.int("statusCode"),
            providerErrorCode = attr?.str("providerErrorCode"),
            retryable = attr?.bool("retryable"),
        )
    }

    /**
     * Lines written so far: the line count of the tool's streamed input —
     * `content` for writes, `new_string` for edits (§3.3's table). The
     * pending projection parses best-effort; the final tool_call replaces
     * it wholesale.
     */
    @Suppress("ReturnCount") // one guard per fallback — writtenLines exact shape
    fun writtenLines(event: JsonObject): Int {
        val partial = input(event) ?: return 0
        val text = partial.str("content") ?: partial.str("new_string") ?: return 0
        return lineCount(text)
    }

    /** Python's str line sense: empty text is 0 lines, otherwise breaks+1. */
    fun lineCount(text: String): Int = when (text.isEmpty()) {
        true -> 0
        false -> text.count { it == '\n' } + 1
    }
}

@Suppress("TooManyFunctions") // reduce + render + the timers: one vocabulary per concern
object LiveTurn {

    /** The live CoT tail's cap — Python's intermediate narration cap (2500 code points). */
    const val COT_TAIL_CP = 2500

    /**
     * The ANSWER tail's cap — Python's `_live_box_body` rendered
     * `text[-3200:]` inside the live box while the turn wrote. The owner
     * (3/11): «it is not arriving… what you say» [translated] — the card counted
     * characters but never showed the words. Restored at the same 3200
     * code points, inside the same `<pre>` the Python used.
     */
    const val ANSWER_TAIL_CP = 3200

    /**
     * The CoT BLOCK's target — the owner's sentence law (22/11: never cut
     * anywhere, always on a completed sentence; 26/11: every 2K, not 1K or
     * 3K): a block fills to ~2K CODE POINTS and seals at the last COMPLETED
     * sentence or paragraph end under it, so every block ends with its final
     * punctuation and the next one opens on a fresh sentence. A sentence that
     * crosses the target seals WHOLE — a block may run past 2K, never
     * mid-sentence ([RenderFold.cotSealCut] owns the law).
     */
    const val COT_BLOCK_TARGET_CP = 2000

    /**
     * The sentence seal's floor — a boundary smaller than this is a stub
     * (the sentence after it crosses the target): it merges with that
     * sentence's own end instead of sealing a noise block. Half the target,
     * the owner's tolerance in numbers.
     */
    const val COT_SEAL_MIN_CP = 1000

    /**
     * The CoT BLOCK's valve — Python's COT_BOX_CAP (reasoning.py, the
     * owner's F43 model verbatim: «a box has a size; when the CoT reaches
     * the cap the box is full and is sent with its number»), kept as the
     * honest last resort: a run with NO sentence end in sight (code-ish
     * thinking, URIs) seals EXACTLY here, mid-run — the old exact law,
     * so a block never outgrows the one Telegram message that expands it.
     */
    const val COT_VALVE_CP = 3000

    /**
     * THE CHILD'S TAIL CAP (12/11): a routed child's live tail rides the
     * parent card card-sized — a glance at the child's words, never the
     * whole narration (the child's full report travels at its dispatch
     * close, born open beneath the card).
     */
    const val CHILD_TAIL_CP = 400

    /**
     * The child tail's freshness window: past this since the child's last
     * routed word the tail hides (silence is data — a finished child's
     * words don't linger on the card; the dispatch close carries the
     * report). Same sense as [STALE_HARD_MS], scoped to the child rows.
     */
    const val CHILD_FRESH_MS = 90_000L

    /** Thinking degrades honestly after this silence — «(30s without events)». */
    const val STALE_SOFT_MS = 20_000L

    /**
     * The CoT's freshness window (v2 §2): a main-agent thought younger than
     * this means the CoT is ACTUALLY flowing — «generating CoT»; past it the
     * honest word is «processing…» (the model may be computing pure).
     */
    const val COT_QUIET_MS = 5_000L

    /** After this the line says the stream is probably CUT — still honest, never fabricated. */
    const val STALE_HARD_MS = 90_000L

    /**
     * One stream event folded into the turn's state. PURE: `now` is
     * injected (the host's `at` when present — the events carry no clock
     * of their own), the `differ` computes an edit's final +N/−M (the
     * daemon passes the SequenceMatcher port), and the seq gap check is
     * the caller's.
     *
     * U5a: THE FOLD LIVES ON THE SPINE — this is the frame edge's
     * convenience (the hub's and the tests' entry point): classify the
     * frame, then one pure step of [RenderSpine.reduce].
     */
    fun reduce(
        state: TurnLive?,
        frame: ServerFrame.StreamEvent,
        nowMs: Long,
        differ: LineDiffer = SimpleLineDiffer,
    ): TurnLive = checkNotNull(reduce(state, classifyFrame(frame, nowMs), differ)) {
        "a frame never clears the turn — the fold's own law"
    }

    // ---- render ------------------------------------------------------------

    /**
     * The status message's TEXT — THE PROCESS (the owner's root law,
     * 2/11: «separate the data from the process properly» [translated]). The card's shape is the
     * desktop pill's mirror: the WORKING header (how long the turn has
     * run), the NOW line (what is executing RIGHT NOW — the verb, the
     * target, that tool's own elapsed; between tools the thinking line,
     * chars only), then the honest pills, the other lanes, the stamps and
     * the CoT row — and the staleness line, which always speaks. The
     * card is redrawn as the chat's LAST message per event; the DATA
     * (outputs, diffs, blocks' text) travels in the feed below it.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // one branch per phase/lane — the message IS the state machine
    fun render(
        state: TurnLive,
        nowMs: Long,
        channelAlive: Boolean,
        verbs: ToolVerbifier = ToolVerbs.MINIMAL,
        /**
         * The daemon's cached PRIZE line (GiftsMenu.workingLine) — the
         * owner's «little prizes section» [translated]: it rides the process card
         * while the turn runs, one line, never the detail (/quota owns
         * that). Null = nothing claimable, or the read is not fresh.
         */
        giftsLine: String? = null,
    ): String {
        // THE OWNER'S RULE («the seconds must not run» [translated]), 5/11 edition: the
        // clock RUNS while the channel is alive and the turn holds no error
        // (a silent model may be legitimately grinding — his «Processing...
        // xS» ticks on); it FREEZES only on a dead channel, a typed error or
        // an api-retry pill — the outage lies he rejected three times. The
        // footer still reports the silence honestly («last event Xm ago»).
        val silence = silenceMs(state, nowMs)
        val frozen = !channelAlive ||
            state.typedError != null ||
            state.apiRetry != null
        val clockNow = if (frozen) (state.lastEventAtMs ?: nowMs) else nowMs
        val elapsed = state.startedAtMs?.let { fmtDur(clockNow - it) } ?: "—"
        val lines = mutableListOf<String>()
        when (val phase = state.phase) {
            is TurnPhase.Idle -> lines.add(
                if (state.attachAwaited) {
                    "👁 <b>«${PyText.esc(state.title)}»</b> attached — no turn running now; " +
                        "the card goes in when the next one starts."
                } else {
                    "💻 <b>«${PyText.esc(state.title)}»</b> — subscribed, nothing running"
                },
            )

            is TurnPhase.Done -> lines.add(
                "${if (state.failedTools > 0) "⚠️" else "✅"} <b>«${PyText.esc(state.title)}»</b>" +
                    " — done: ${PyText.esc(phase.stopReason)}",
            )

            is TurnPhase.Thinking -> {
                lines.add(workingHead(state.title, elapsed))
                // v2 §2: the pure-computing state vs the CoT actually
                // flowing. The freshness reads the REAL clock — a frozen
                // card (silence, dead channel, error) is never «generating»;
                // its honest word is «processing…» plus the staleness line.
                val fresh = state.lastThoughtAtMs != null && nowMs - state.lastThoughtAtMs < COT_QUIET_MS
                lines.add(
                    if (fresh) {
                        "🧠 <b>generating CoT</b> · ${phase.chars} chars · ${fmtDur(clockNow - phase.sinceMs)}"
                    } else {
                        "🧠 <b>processing…</b>${stalenessWord(silence, channelAlive)}"
                    },
                )
            }

            is TurnPhase.Writing -> {
                lines.add(workingHead(state.title, elapsed))
                if (phase.tool == null) {
                    // THE WORDS, NOT THE COUNT (owner, 3/11): Python's live
                    // box rendered `text[-3200:]` inside a <pre> while the
                    // turn wrote — the card speaks the answer AS IT STREAMS.
                    if (state.answerTail.isNotBlank()) {
                        // the block the model is WRITING gets its language:
                        // the last fence marker decides (open with a word →
                        // tag; a bare close → the rest is prose)
                        val language = CodeLang.ofStreamingTail(state.answerTail)
                        val body = PyText.esc(state.answerTail)
                        lines.add(
                            if (language == null) {
                                "<pre>$body</pre>"
                            } else {
                                "<pre><code class=\"language-$language\">$body</code></pre>"
                            },
                        )
                    }
                    lines.add(
                        "✍️ <b>writing the answer</b> · ${phase.rawChars} chars · " +
                            fmtDur(clockNow - phase.sinceMs),
                    )
                } else {
                    val lane = phase.toolId?.let { id -> state.tools.firstOrNull { it.toolId == id } }
                    val verb = verbs.of(lane?.name ?: phase.tool ?: "", lane?.input, lane?.isMcp ?: false)
                    lines.addAll(verbLines(verb, lane, phase, clockNow, silence, channelAlive))
                }
            }
        }
        // the socket drop is a STATE, not a background detail: the phase line
        // must never pretend a turn is alive while the channel reconnects
        if (!channelAlive && state.phase !is TurnPhase.Done) {
            lines.add("📡 channel down — reconnecting… (last signal ${fmtDur(silence)} ago)")
        }
        state.interaction?.let { lines.add("${it.emoji} waiting: ${PyText.esc(it.title ?: it.kind)}") }
        state.typedError?.let { pill ->
            val quota = if (pill.isQuota) " · 💳 QUOTA" else ""
            lines.add("💀 <b>error:</b> ${pill.line()}$quota")
        }
        // THE OWNER'S PRIZE SECTION (3/11): while the turn runs, the card
        // says a prize can be claimed — the WORKING states only (a Done
        // card is a verdict, not a shelf); /quota carries the detail.
        if (state.phase is TurnPhase.Thinking || state.phase is TurnPhase.Writing) {
            giftsLine?.takeIf { it.isNotBlank() }?.let(lines::add)
        }
        // the lanes, BOUNDED (the owner's 30/10 corpse card: a dead
        // subagent's bash lane ticked «43m23s» forever): only the most
        // recent open lanes — the NOW lane already spoke, first under the
        // header. A lane with no event for [LANE_FROZEN_MS] renders FROZEN
        // — dimmed, its clock stopped at its last real event.
        val nowLaneId = (state.phase as? TurnPhase.Writing)?.toolId
        state.tools.asSequence()
            .filter { it.status == null && it.toolId != nowLaneId }
            .sortedByDescending { it.touchedAtMs }
            .take(LANE_OPEN_CAP)
            .forEach { lines.add(laneLine(it, verbs, clockNow, nowMs)) }
        // sealed lanes carry their verdict — the edit's +N/−M, the shell's
        // output lines (the fork's stream carries NO live tool output; the
        // output lands at close, counted once) — most recent last
        state.tools.filter { it.status != null && (it.added != null || it.removed != null || it.outputLines != null) }
            .takeLast(LANE_STAMP_CAP)
            .forEach { lines.add(stampLine(it, verbs)) }
        state.subagentLanes.forEach { (laneId, child) ->
            val lane = state.tools.firstOrNull { it.toolId == laneId }
            lines.add(
                "🤖 <b>${PyText.esc(childName(lane, laneId))}</b> · 🧠 ${fmtKDecimal(child.cotChars.toLong())} · " +
                    "✍️ ${fmtKDecimal(child.answerChars.toLong())} · " +
                    fmtDur(clockNow - child.lastDeltaAtMs) + " since its last word",
            )
        }
        // THE NEWEST CHILD'S WORDS (12/11): the live tail of the child that
        // spoke last — the answer once it writes, the thinking before —
        // capped card-sized. A silent child's tail hides past the freshness
        // window (silence is data; the dispatch close wipes the window with
        // the child's report born open beneath the card).
        state.subagentLanes.maxByOrNull { it.value.lastDeltaAtMs }?.let { (laneId, child) ->
            val tail = child.liveTail
            if (tail.isNotBlank() && clockNow - child.lastDeltaAtMs < CHILD_FRESH_MS) {
                val shown = PyText.take(tail, CHILD_TAIL_CP)
                val language = CodeLang.ofStreamingTail(shown)
                lines.add(
                    if (language == null) {
                        "<pre>${PyText.esc(shown)}</pre>"
                    } else {
                        "<pre><code class=\"language-$language\">${PyText.esc(shown)}</code></pre>"
                    },
                )
            }
        }
        // the fork's own pill — the honest difference between «z.ai down» and «I typed too much»
        state.apiRetry?.let { pill ->
            val suffix = pill.errorStatus?.let { " (HTTP $it)" } ?: ""
            lines.add("⚠️ ${PyText.esc(ApiRetryText.line(pill, nowMs))}$suffix")
        }
        cotRow(state)?.let(lines::add)
        // THE HEART IS DEAD (the owner's 30/10 verdict on the 💓): liveness
        // is the per-box counters themselves plus this sober line — «live»
        // with the honest silence while the stream moves or waits;
        // «frozen» when the channel is down, the turn errored, the retry
        // pill holds or the stream is cut (the clocks above already froze).
        val live = channelAlive && state.typedError == null && state.apiRetry == null &&
            silence < STALE_HARD_MS
        lines.add(
            if (live) "live · last event ${fmtDur(silence)} ago · ${state.doneTools} done"
            else "frozen · ${fmtDur(silence)} without events · ${state.doneTools} done",
        )
        return lines.joinToString("\n")
    }

    /** THE WORKING HEADER — the owner's 5/11 words: «⏳ Processing... 3m 51s — «title»» [translated]. */
    private fun workingHead(title: String, elapsed: String): String =
        "⏳ <b>Processing... $elapsed</b> — «${PyText.esc(title)}»"

    /**
     * A child row's name — the same ladder as Keyboards.subagentName (the
     * spawn's `description`, the event's title, the tool name) inlined here:
     * Keyboards sits above this file in the module's graph (it reads
     * BotCommands), and the card's render must not pull the menus in.
     */
    private fun childName(lane: ToolLive?, laneId: String): String {
        val named = lane?.input?.str("description")?.takeIf { it.isNotBlank() }
            ?: lane?.title?.takeIf { it.isNotBlank() && it != lane.name }
            ?: lane?.name
            ?: laneId.takeLast(SUBAGENT_ID_TAIL)
        return named
    }

    /**
     * One open lane's line: the verb + its detail (the shell's command, the
     * file), the growing counts, the timer — FROZEN and dimmed when the
     * lane died. The fork streams no tool output while a tool runs (the
     * adapter's projection carries `content` only on the result update),
     * so the line shows the command + elapsed, never a fake output tail.
     */
    private fun laneLine(lane: ToolLive, verbs: ToolVerbifier, clockNow: Long, nowMs: Long): String {
        val verb = verbs.of(lane.name, lane.input, lane.isMcp)
        val detail = detailOf(PathName.shaped(verb.detail, DETAIL_CP))
        // a dispatch lane whose child was ACKed never freezes: the child runs
        // as its OWN session (the sa: attach's card is the honest view) and
        // the parent stream carries nothing until the dispatch result — a
        // frozen claim we cannot verify would be a lie in the other direction
        val frozenLane = lane.subagentAgentId == null && nowMs - lane.touchedAtMs >= LANE_FROZEN_MS
        return if (frozenLane) {
            "❄️ <i>${verb.head()}$detail${laneCounts(lane)} · ${fmtDur(lane.touchedAtMs - lane.openedAtMs)} · " +
                "frozen · ${fmtDur(nowMs - lane.touchedAtMs)} without events</i>"
        } else {
            "${verb.head()}$detail${laneCounts(lane)} · ${fmtDur(clockNow - lane.openedAtMs)}"
        }
    }

    /**
     * The lane's counts: the live +N/−M for edits, the streamed lines
     * otherwise. «0 lines» is an INVENTED number (the fork streams no
     * tool output while a tool runs) — when nothing streams the box says
     * honestly where the output will appear: at close.
     */
    private fun laneCounts(lane: ToolLive): String = when {
        lane.added != null || lane.removed != null -> " · 🟢 +${lane.added ?: 0} · 🔴 −${lane.removed ?: 0}"
        lane.lines > 0 -> " · ${lane.lines} lines"
        else -> " · output at close"
    }

    /** One closed lane's verdict line: the runtime (REAL, both anchors are
     *  real events — frozen-clock-safe, v2 §5), the edit's diff, the
     *  output's lines. */
    private fun stampLine(lane: ToolLive, verbs: ToolVerbifier): String {
        val mark = when (lane.status) {
            "failed" -> " ❌"
            "denied", "stopped" -> " ⏹️"
            else -> ""
        }
        val runtime = lane.lastUpdateAtMs?.let { " · ${fmtDur(it - lane.openedAtMs)}" } ?: ""
        val verdict = when {
            lane.added != null || lane.removed != null -> "🟢 +${lane.added ?: 0} · 🔴 −${lane.removed ?: 0}"
            lane.outputLines != null -> "${lane.outputLines} output lines"
            else -> PyText.esc(lane.status ?: "done")
        }
        val who = toolLabel(lane.name)
        return "${verbs.of(lane.name, lane.input, lane.isMcp).emoji} ${PyText.esc(who)}$runtime · $verdict$mark"
    }

    /**
     * The NOW line(s) for a tool (v2 §3): the tool's OWN elapsed (the fold
     * anchored the phase on the lane's openedAtMs; the timer runs on
     * [clockNow] — the frozen clock, never the present) + the staleness
     * word — and, for the two families the owner reads RAW, the target
     * itself: the shell's complete command in a bash code block (≤
     * [COMMAND_CARD_CP] rides the card; longer shows the head and promises
     * the feed — never elided mid-command there), the edit's elided path +
     * its LIVE diff. Other tools keep the one-line verb + detail.
     */
    // one branch per family (shell / write-edit / the rest) — the NOW line IS the state machine
    @Suppress("CyclomaticComplexMethod")
    private fun verbLines(
        verb: ToolVerb,
        lane: ToolLive?,
        phase: TurnPhase.Writing,
        clockNow: Long,
        silence: Long,
        channelAlive: Boolean,
    ): List<String> {
        val stale = stalenessWord(silence, channelAlive)
        val timer = fmtDur(clockNow - phase.sinceMs)
        val name = lane?.name ?: phase.tool ?: ""
        return when {
            lane != null && name in SHELL_TOOLS -> {
                val head = "${verb.emoji} <b>${PyText.esc(toolLabel(name))}</b> · $timer$stale"
                val cmd = TranscriptFeed.commandOf(lane.input)
                    ?.takeIf { it.isNotBlank() }
                listOf(head) + (cmd?.let(::commandBlock) ?: emptyList())
            }

            lane != null && name in WRITE_EDIT_TOOLS ->
                listOf(editNowLine(verb, lane, timer, stale))

            else -> {
                val detail = detailOf(PathName.shaped(verb.detail, DETAIL_CP))
                val counts = when {
                    lane != null && (lane.added != null || lane.removed != null) ->
                        " · 🟢 +${lane.added ?: 0} · 🔴 −${lane.removed ?: 0}"

                    phase.lines > 0 -> " · ${phase.lines} lines"

                    lane != null -> laneCounts(lane) // «output at close» — the fork streams no live output
                    else -> ""
                }
                listOf("${verb.head()}$detail$counts · $timer$stale")
            }
        }
    }

    /**
     * The shell's command block (v2 §5): Telegram's bash highlighting is
     * the closest to «black background, green letters» [translated] — a message cannot force
     * colors, that is the honest ceiling. ≤ [COMMAND_CARD_CP] code points
     * ride complete; longer shows the head and promises the feed (which
     * speaks the command ONCE, complete).
     */
    private fun commandBlock(cmd: String): List<String> = when {
        PyText.cpLength(cmd) <= COMMAND_CARD_CP -> listOf(
            "<pre><code class=\"language-${CodeLang.SHELL}\">" +
                "${PyText.esc(CommandShape.shape(cmd))}</code></pre>",
        )

        else -> listOf(
            "<pre><code class=\"language-${CodeLang.SHELL}\">" +
                "${PyText.esc(CommandShape.shape(PyText.take(cmd, COMMAND_CARD_CP)))}</code></pre>",
            "✂️ … the full command goes in the feed",
        )
    }

    /** The edit's NOW line (v2 §3): path through the name-first law (v2 §7),
     *  the LIVE +N/−M from the folding differ (a bare Write has no old side —
     *  its streamed lines are the honest feedback instead). */
    private fun editNowLine(verb: ToolVerb, lane: ToolLive, timer: String, stale: String): String {
        val path = lane.input?.str("file_path") ?: lane.input?.str("path") ?: ""
        val target = if (path.isEmpty()) "" else " — <code>${PyText.esc(PathName.detail(path))}</code>"
        val counts = when {
            lane.added != null || lane.removed != null -> " · 🟢 +${lane.added ?: 0} · 🔴 −${lane.removed ?: 0}"
            lane.lines > 0 -> " · ${lane.lines} lines"
            else -> ""
        }
        return "${verb.emoji} <b>${PyText.esc(toolLabel(lane.name))}</b> · $timer$target$counts$stale"
    }

    private fun detailOf(shaped: String): String =
        if (shaped.isNotEmpty()) " <code>${PyText.esc(shaped)}</code>" else ""

    /** The honest staleness word — silence is data, never a hidden spinner. */
    internal fun stalenessWord(silenceMs: Long, channelAlive: Boolean): String = when {
        !channelAlive -> "" // the reconnect line already speaks
        silenceMs >= STALE_HARD_MS ->
            " (${fmtDur(silenceMs)} without events — stream cut?)"
        silenceMs >= STALE_SOFT_MS -> " (${fmtDur(silenceMs)} without events)"
        else -> ""
    }

    private fun silenceMs(state: TurnLive, nowMs: Long): Long =
        nowMs - (state.lastEventAtMs ?: state.startedAtMs ?: nowMs)

    /**
     * The CoT ROW — the card's one-liner for the thinking (the owner,
     * 2/11: «I decide whether I read them or not once the 3k button
     * filled up» [translated]): the sealed blocks' count and the pending fill, CHARS
     * ONLY. The text itself lives in the collapsed block messages below
     * the card (the tap opens each one in place) — the tail never spills.
     */
    internal fun cotRow(state: TurnLive): String? {
        val blocks = state.cotBlocks.size
        val pending = PyText.cpLength(state.cotPending)
        val blocksWord = when {
            blocks == 0 -> null
            blocks == 1 -> "1 folded block"
            else -> "$blocks folded blocks"
        }
        val pendingWord = if (pending == 0) null else "${fmtKDecimal(pending.toLong())} on the way"
        return when {
            blocksWord == null && pendingWord == null -> null
            else -> "📖 CoT: " + listOfNotNull(blocksWord, pendingWord).joinToString(" · ")
        }
    }

    /** Python's «cot 1.2K» — thousands with one decimal. */
    internal fun fmtK(n: Int): String = when {
        n >= K_FROM -> {
            val text = String.format(java.util.Locale.ROOT, "%.1f", n / K_DIVISOR)
            text.removeSuffix(".0") + "K"
        }

        else -> n.toString()
    }

    /**
     * v2's number law: K/M rungs with DECIMAL COMMA, trailing zeros
     * trimmed, FLOORED — never rounds into the next rung («1000k» cannot
     * exist), and the M rung starts exactly at 1_000_000 (1M, never
     * «1000k»). Spoken by the pings, the CoT row's «on the way» and the
     * sealed blocks' «generated Xk»; the card's phase lines keep raw counts.
     */
    internal fun fmtKDecimal(n: Long): String = when {
        n < K_FROM -> n.toString()
        n < M_FROM -> rung(n, K_FROM.toLong()) + "k"
        else -> rung(n, M_FROM) + "M"
    }

    /** The rung's text: floor at two decimals, comma decimal, zeros trimmed. */
    private fun rung(n: Long, divisor: Long): String {
        val hundredths = n * 100 / divisor
        val whole = hundredths / 100
        val frac = (hundredths % 100).toString().padStart(2, '0').trimEnd('0')
        return if (frac.isEmpty()) "$whole" else "$whole,$frac"
    }

    /**
     * True when the card still wears the fallback title — the sid's tail
     * («644150daf013», the owner's 30/10 verdict): the stream's
     * session_info_update title never arrives for some sessions, so the
     * history's tasks-index is resolved instead ([LivePublisher]).
     */
    fun isFallbackTitle(taskId: String, title: String): Boolean = title == taskId.takeLast(TITLE_TAIL)

    /**
     * The seal of the status message at Done — one line, the record of the
     * turn (the card's LAST shape: the process's one-line summary).
     */
    fun sealText(state: TurnLive, nowMs: Long): String {
        val phase = state.phase as? TurnPhase.Done ?: return render(state, nowMs, true)
        val total = state.startedAtMs?.let { fmtDur(nowMs - it) } ?: "?"
        val error = state.typedError?.let { "\n💀 ${it.line()}" + if (it.isQuota) " · 💳 QUOTA" else "" } ?: ""
        val blocks = when {
            state.cotBlocks.isEmpty() -> ""
            else -> {
                val n = state.cotBlocks.size
                " · $n CoT block${if (n == 1) "" else "s"}"
            }
        }
        return "✅ <b>«${PyText.esc(state.title)}»</b> — ${PyText.esc(phase.stopReason)} in $total · " +
            "🧠 ${state.thoughtChars} chars · 🔧 ${state.doneTools} tools" +
            blocks +
            (if (state.usageTokens != null) " · ${state.usageTokens} tok" else "") +
            error
    }

    /** Seconds → «42s» / «3m12s» / «1h02m» — the timers' one spelling. */
    fun fmtDur(ms: Long): String {
        val totalSeconds = ms / 1000
        return when {
            totalSeconds < SECONDS_PER_MINUTE -> "${totalSeconds}s"
            totalSeconds < SECONDS_PER_HOUR ->
                "${totalSeconds / SECONDS_PER_MINUTE}m${pad2(totalSeconds % SECONDS_PER_MINUTE)}s"
            else ->
                "${totalSeconds / SECONDS_PER_HOUR}h${pad2((totalSeconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE)}m"
        }
    }

    /** tail by CODE POINTS (Python str semantics — the spectator's lesson). */
    fun takeLastCodePoints(text: String, n: Int): String {
        val cps = text.codePointCount(0, text.length)
        if (cps <= n) return text
        val from = text.offsetByCodePoints(0, cps - n)
        return text.substring(from)
    }

    private fun pad2(n: Long): String = if (n < TEN) "0$n" else "$n"

    private const val LANE_OPEN_CAP = 5
    private const val LANE_STAMP_CAP = 2
    private const val DETAIL_CP = 60

    /**
     * The card's command budget (v2 §3): a bash command up to this many
     * code points rides the card COMPLETE inside the bash block; longer
     * shows the head and promises the feed (which speaks it once, whole).
     */
    const val COMMAND_CARD_CP = 1800

    /**
     * A plain lane with no event for this long renders FROZEN — its clock
     * stops (the doctrine) and the line dims. 10 minutes: a pending
     * elicitation or a slow legit run stays live well under it; the
     * owner's corpse («Bash · 0 lines · 43m23s») is far past it.
     */
    const val LANE_FROZEN_MS = 600_000L

    private const val TEN = 10L
    private const val SECONDS_PER_MINUTE = 60L
    private const val SECONDS_PER_HOUR = 3600L
    private const val M_FROM = 1_000_000L

    /** The fallback title's length — the sid's tail («644150daf013»). */
    internal const val TITLE_TAIL = 12
    private const val SUBAGENT_ID_TAIL = 6
    private const val K_FROM = 1000
    private const val K_DIVISOR = 1000.0
}
