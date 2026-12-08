package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach

/**
 * THE SHADOW SPINE'S VERDICT (B4, docs/u5-render-design.md 29/11). What one
 * paired comparison DENOTES: the staged composition's state measured against
 * the production fold's state at the same frame. `Same` = the accumulators
 * agree; `ConflateLag` = the only differences are thinking-owned fields
 * where the spine sits AT OR BELOW the hub — the CoT lane's
 * `Conflate = Latest(1)` drop law (kap LAWS.md §2) makes the spine's
 * thinking a LOWER BOUND, not a bug; `Diverged` = any other difference — a
 * real finding about the fold path the soak exists to surface.
 *
 * THE FEED IS THE HUB'S OWN RECEIPT: [AcceptedFrame] carries the frame the
 * hub ACCEPTED (the gate output — divergence isolates the fold path, never
 * the gates), the stamp its fold used, and the fold's own post-state. The
 * collector pairs each spine-emitted state with the receipt FOR THE SAME
 * FRAME (by seq — [TurnLive.lastSeq] is the last frame's seq on both
 * sides), so the comparison cannot race the hub's mutex: both sides folded
 * that exact frame.
 *
 * THE PROJECTION IS THE LAW's EDGE (hub-verb-owned state is OUT): `title`
 * (Retitle), `staleMs` (Tick), `lastSeq` (Keepalive), `boxes`
 * (BoxBorn/Page), `watchedLane` (ScopeLane) and the child-routing state
 * (`subagentLanes` + the rebase tool lanes) fold from hub verbs the
 * shadow's frame flow never carries — comparing them would log the HUB's
 * own verbs as divergence. Everything the accepted frames own is compared.
 *
 * KNOWN, HONEST FINDINGS this machine is built to log (not noise): a
 * reconnect's Resync/StreamRebase and a merged burst's lane reorder move
 * the hub's windows/phase in ways the frame-only shadow cannot mirror —
 * those Diverged rows are the flip decision's data.
 */
/** The hub's fold receipt: one ACCEPTED frame, its stamp, its fold's post-state. */
data class AcceptedFrame(
    val frame: ServerFrame.StreamEvent,
    /** The stamp [LiveHub.apply] folded with — the shadow replays the hub's clocks. */
    val nowMs: Long,
    /** The accumulator right after that frame's fold — the pair's truth side. */
    val after: TurnLive?,
)

/** The three-valued verdict of one paired comparison (the unit's ADT). */
sealed interface ShadowVerdict {
    /** The projections agree — the fold and the staged spine said the same thing. */
    data object Same : ShadowVerdict

    /**
     * The spine's thinking is a LOWER bound: the CoT lane conflated buffered
     * deltas by design ([lower] names the fields where the spine sits
     * below the hub). Nothing else differed.
     */
    data class ConflateLag(val lower: List<String>) : ShadowVerdict

    /** A real disagreement — [fields] names each one, spine value vs hub value. */
    data class Diverged(val fields: List<FieldDiff>) : ShadowVerdict
}

/** One diverged field: its name and both sides' rendered values. */
data class FieldDiff(val field: String, val spine: String, val hub: String)

/** One observation of the machine: a verdict, or the pairing's own miss. */
sealed interface ShadowBeat {
    /** A judged pair: the frame's seq and the verdict it earned. */
    data class Judged(val seq: Long, val verdict: ShadowVerdict) : ShadowBeat

    /** The spine emitted a state whose seq had no receipt — the shadow fell behind. */
    data class Missed(val seq: Long) : ShadowBeat
}

/** The pairing buffer's ceiling — consumed receipts leave immediately; only conflated frames accumulate. */
internal const val SHADOW_PAIR_CAP = 1024

/** The hub tap's SharedFlow slack (the daemon's wiring) — bursts ride, overflow drops the OLDEST receipt. */
const val SHADOW_BUFFER = 256

/** The unpaired-emissions line's rung — the shadow speaks its lag every so often, not per emission. */
internal const val MISSED_LOG_EVERY = 50

/** The stats line's rung — one heartbeat of the soak per this many comparisons. */
internal const val STATS_LINE_EVERY = 200

/**
 * THE COMPARATOR (total, pure): the spine's state against the hub's, field
 * by field. The EXACT fields (the exact lane's and the frames' own truth)
 * must agree outright; the THINKING fields may sit lower on the spine side
 * (the conflating lane's drop law) — that, and only that, reads
 * [ShadowVerdict.ConflateLag]. A thinking field ABOVE the hub is not a
 * lower bound — it diverges. A phase-only difference with every thinking
 * value equal is the merged burst's reorder (the design's own note), never
 * conflate lag — it diverges honestly.
 */
fun compareStates(spine: TurnLive?, hub: TurnLive?): ShadowVerdict = when {
    spine == null && hub == null -> ShadowVerdict.Same
    spine == null || hub == null -> ShadowVerdict.Diverged(
        listOf(FieldDiff("state", describe(spine), describe(hub))),
    )

    else -> {
        val exact = exactDiffs(spine, hub)
        val think = thinkingSide(spine, hub)
        when {
            exact.isEmpty() && think.diffs.isEmpty() -> ShadowVerdict.Same
            exact.isEmpty() && think.compliant -> ShadowVerdict.ConflateLag(think.diffs.map { it.field })
            else -> ShadowVerdict.Diverged(exact + think.diffs)
        }
    }
}

/** The thinking fields' verdict side: the diffs found, and whether every one is a lawful lower bound. */
private class ThinkingSide(val diffs: List<FieldDiff>, val compliant: Boolean)

/**
 * The thinking-owned fields: [TurnLive.thoughtChars], the CoT blocks (a
 * prefix — the fold only appends sealed blocks), the CoT windows
 * (`cotPending`, `cotTail`), [TurnLive.lastThoughtAtMs], [TurnLive.phase]
 * when the hub is Thinking, and [TurnLive.apiRetry] when the hub cleared a
 * pill a dropped delta would have cleared (the lost `apiRetry = null` of
 * [reduceThought]). Compliance = the spine's value is at or below the
 * hub's, field by field, in the drop law's own direction.
 */
private fun thinkingSide(spine: TurnLive, hub: TurnLive): ThinkingSide {
    val diffs = buildList {
        if (spine.thoughtChars != hub.thoughtChars) {
            add(diff("thoughtChars", spine.thoughtChars, hub.thoughtChars))
        }
        if (spine.cotBlocks != hub.cotBlocks) {
            add(FieldDiff("cotBlocks", "n=${spine.cotBlocks.size}", "n=${hub.cotBlocks.size}"))
        }
        if (spine.cotPending != hub.cotPending) {
            add(textDiff("cotPending", spine.cotPending, hub.cotPending))
        }
        if (spine.cotTail != hub.cotTail) {
            add(textDiff("cotTail", spine.cotTail, hub.cotTail))
        }
        if (spine.lastThoughtAtMs != hub.lastThoughtAtMs) {
            add(diff("lastThoughtAtMs", spine.lastThoughtAtMs, hub.lastThoughtAtMs))
        }
        if (spine.apiRetry != hub.apiRetry) {
            add(diff("apiRetry", spine.apiRetry, hub.apiRetry))
        }
        if (spine.phase != hub.phase) {
            add(diff("phase", spine.phase, hub.phase))
        }
    }
    val textsDiffer = diffs.any { it.field in THINKING_TEXT_FIELDS }
    val compliant = lowerOrEqual(spine, hub, textsDiffer)
    return ThinkingSide(diffs, compliant)
}

/** The thinking fields whose values are text — the reorder-vs-conflate clause reads them. */
private val THINKING_TEXT_FIELDS = setOf("thoughtChars", "cotBlocks", "cotPending", "cotTail")

/**
 * The compliance table, one row per thinking field — `false` the moment any
 * field sits OUTSIDE the drop law's direction (the spine above the hub, or
 * a phase difference with nothing else moving — the merge's reorder, not
 * conflation).
 */
// one guard row per thinking field — the compliance table IS the shape (the reducer's own idiom)
@Suppress("ReturnCount", "CyclomaticComplexMethod")
private fun lowerOrEqual(spine: TurnLive, hub: TurnLive, textsDiffer: Boolean): Boolean {
    if (spine.thoughtChars > hub.thoughtChars) return false
    // the blocks are NOT prefix-aligned across a conflate boundary: a drop
    // moves the flush points, so the spine's [b1] may sit inside the hub's
    // single [b1+b2]. The honest lower bound is the count and the total.
    if (spine.cotBlocks.size > hub.cotBlocks.size) return false
    if (spine.cotBlocks.sumOf { PyText.cpLength(it) } > hub.cotBlocks.sumOf { PyText.cpLength(it) }) return false
    if (PyText.cpLength(spine.cotPending) > PyText.cpLength(hub.cotPending)) return false
    if (PyText.cpLength(spine.cotTail) > PyText.cpLength(hub.cotTail)) return false
    val spineStamp = spine.lastThoughtAtMs
    val hubStamp = hub.lastThoughtAtMs
    if (spineStamp != null && (hubStamp == null || spineStamp > hubStamp)) return false
    val spineRetry = spine.apiRetry
    if (spineRetry != null && spineRetry != hub.apiRetry) return false
    if (spine.phase != hub.phase) {
        // The phase's move is conflate-owned in exactly three shapes: the
        // hub sits Thinking on a delta the spine dropped (a post-seal
        // delta included — the spine can never exceed the hub); BOTH sit
        // Writing and only the anchor moved (the hub entered the phase
        // after a dropped delta; the tool inside is the exact lane's,
        // equal by construction); or the SPINE is Done and the hub is not
        // (the hub escaped the SHARED seal only through dropped deltas'
        // cascade — the next exact event writes on the hub, stays sealed
        // on the spine). Anything else is the merge's reorder — a
        // finding, not a bound.
        val conflateOwned = when {
            hub.phase is TurnPhase.Thinking -> true
            hub.phase is TurnPhase.Writing && spine.phase is TurnPhase.Writing -> true
            spine.phase is TurnPhase.Done -> true
            else -> false
        }
        if (!conflateOwned || !textsDiffer) return false
    }
    return true
}

/**
 * The EXACT fields — the exact lane's verdicts and the frames' own clocks:
 * any difference diverges, in either direction. THE SCALAR ROWS are the
 * projection table (name, spine value, hub value — inequality speaks);
 * the text fields and the tools render through their own shapes. The
 * tools compare through the frame-owned projection ([frameOwnedTools])
 * so the child routing's rebase lanes never read as divergence.
 */
private fun exactDiffs(spine: TurnLive, hub: TurnLive): List<FieldDiff> {
    val rows: List<Triple<String, Any?, Any?>> = listOf(
        Triple("taskId", spine.taskId, hub.taskId),
        Triple("startedAtMs", spine.startedAtMs, hub.startedAtMs),
        Triple("attachAwaited", spine.attachAwaited, hub.attachAwaited),
        Triple("lastEventAtMs", spine.lastEventAtMs, hub.lastEventAtMs),
        Triple("answerChars", spine.answerChars, hub.answerChars),
        Triple("proseSpent", spine.proseSpent.size, hub.proseSpent.size),
        Triple("doneTools", spine.doneTools, hub.doneTools),
        Triple("failedTools", spine.failedTools, hub.failedTools),
        Triple("interaction", spine.interaction, hub.interaction),
        Triple("typedError", spine.typedError, hub.typedError),
        Triple("usageTokens", spine.usageTokens, hub.usageTokens),
    )
    val scalars = rows.filter { it.second != it.third }.map { diff(it.first, it.second, it.third) }
    val texts = listOf(
        textDiff("answerTail", spine.answerTail, hub.answerTail),
        textDiff("prosePending", spine.prosePending, hub.prosePending),
        textDiff("answerAtSeal", spine.answerAtSeal ?: "", hub.answerAtSeal ?: ""),
    ).filter { it.spine != it.hub }
    val tools = frameOwnedTools(spine).let { spineTools ->
        val hubTools = frameOwnedTools(hub)
        val toolDiff = FieldDiff("tools", toolsSummary(spineTools), toolsSummary(hubTools))
        if (spineTools != hubTools) listOf(toolDiff) else emptyList()
    }
    return scalars + texts + tools
}

/**
 * THE FRAME-OWNED TOOLS: the lanes the accepted frames could fold. The
 * child routing's rebase ([LiveHub]'s foldChildTool) ALWAYS sets BOTH
 * `parentToolUseId` and `subagentAgentId` on its inner lanes — the pair is
 * the rebase's own mark. A frame-owned lane never carries the pair: a
 * mirrored child tool keeps its `parentToolUseId` but its
 * `subagentAgentId` rides only a launch ACK (a root frame, no parent).
 * Excluding the pair is conservative — a false-excluded lane hides, a
 * false-included lane lies.
 */
internal fun frameOwnedTools(state: TurnLive): List<ToolLive> =
    state.tools.filterNot { it.parentToolUseId != null && it.subagentAgentId != null }

/** The tools' log line: the ids and their states, not the lanes' whole bodies. */
private fun toolsSummary(tools: List<ToolLive>): String =
    tools.joinToString(",") { "${it.toolId}:${it.name}:${it.status ?: "open"}" }

/** A scalar field's diff, rendered. */
private fun diff(field: String, spine: Any?, hub: Any?): FieldDiff =
    FieldDiff(field, describe(spine), describe(hub))

/** A text field's diff: lengths and short heads — a CoT never rides whole into a log. */
private fun textDiff(field: String, spine: String, hub: String): FieldDiff =
    FieldDiff(field, textShape(spine), textShape(hub))

/** The log-safe shape of a text: its code-point length plus a short head. */
private fun textShape(text: String): String =
    "cp=${PyText.cpLength(text)} head=«${head(text)}»"

/** A diff's text head — one glance, never the whole CoT in a log line. */
private const val HEAD_CP = 40

/** The first [HEAD_CP] code points, newlines made visible. */
private fun head(text: String): String {
    val flat = text.replace("\n", "⏎")
    return if (PyText.cpLength(flat) <= HEAD_CP) flat else PyText.take(flat, HEAD_CP) + "…"
}

/** A rendered value's ceiling — the diff names the field, never dumps a lane. */
private const val DESCRIBE_CAP = 200

private fun describe(value: Any?): String = when (value) {
    null -> "null"
    else -> value.toString().take(DESCRIBE_CAP)
}

/**
 * THE PAIRING'S HOLDER — the receipts the hub already folded, by seq. A
 * named holder (the immutability law's sanctioned shape for a buffer): the
 * map is private, the moves are the three verbs, and the eviction keeps the
 * bound. The spine consumes a receipt exactly once; only conflated frames
 * accumulate toward [SHADOW_PAIR_CAP].
 */
private class Receipts {
    private val bySeq = LinkedHashMap<Long, TurnLive?>()

    fun record(seq: Long, after: TurnLive?) {
        bySeq[seq] = after
        // the bound as a fold: the oldest receipts leave, the newest SHADOW_PAIR_CAP stay
        bySeq.keys.toList().dropLast(SHADOW_PAIR_CAP).forEach { key -> bySeq.remove(key) }
    }

    fun take(seq: Long): TurnLive? = bySeq.remove(seq)
}

/**
 * THE MACHINE (effects only at [run]'s edge): the hub's receipts feed the
 * STAGED composition ([spineOf] — the exact stages [spine] runs), every
 * emitted state pairs with its frame's receipt, every pair is judged. The
 * ticker is [emptyFlow] ON PURPOSE: the tick stage moves only `staleMs`,
 * which the projection excludes — the tick lane's verdict is vacuous here
 * by the design's own law (a tick proves nothing about the model).
 */
class SpineShadow(
    private val accepted: Flow<AcceptedFrame>,
    private val differ: LineDiffer = SimpleLineDiffer,
) {

    fun beats(): Flow<ShadowBeat> {
        val receipts = Receipts()
        return accepted
            .onEach { receipts.record(it.frame.seq, it.after) }
            .map { StampedFrame(it.frame, it.nowMs) }
            .let { stamped -> spineOf(stamped, emptyFlow(), differ) }
            .mapNotNull { state -> state?.lastSeq?.let { seq -> seq to state } }
            .map { (seq, spineState) ->
                val hub = receipts.take(seq)
                if (hub == null) {
                    ShadowBeat.Missed(seq)
                } else {
                    ShadowBeat.Judged(seq, compareStates(spineState, hub))
                }
            }
    }

    /**
     * THE SOAK's VOICE (the noise law): `Same` counts silently;
     * `ConflateLag` speaks ONCE per episode (after any drop the shadow IS a
     * lower bound forever — per-emission logs would be spam); every
     * `Diverged` speaks at WARN with its fields; the stats line lands every
     * 200 comparisons. The counters are a FOLD — the stats are one
     * immutable value per beat, no cell anywhere.
     */
    suspend fun run(logInfo: (String) -> Unit, logWarn: (String) -> Unit) {
        beats()
            .fold(ShadowStats()) { stats, beat ->
                val (next, lines) = stats.step(beat)
                lines.forEach { line -> if (line.loud) logWarn(line.text) else logInfo(line.text) }
                next
            }
    }
}

/** One spoken line of the soak: its level rides with the text. */
data class ShadowLine(val loud: Boolean, val text: String)

/** The soak's counters, folded — one immutable value per beat. */
data class ShadowStats(
    val compared: Int = 0,
    val same: Int = 0,
    val lag: Int = 0,
    val diverged: Int = 0,
    val missed: Int = 0,
    val inLagEpisode: Boolean = false,
) {
/** One beat's step: the next stats and the log lines it speaks. Pure. */
fun step(beat: ShadowBeat): Pair<ShadowStats, List<ShadowLine>> = when (beat) {
        is ShadowBeat.Missed -> {
            val missed = this.missed + 1
            val lines = if (missed % MISSED_LOG_EVERY == 0) {
                listOf(
                    ShadowLine(
                        false,
                        "shadow spine: $missed unpaired emissions — the shadow is falling behind the hub",
                    ),
                )
            } else {
                emptyList()
            }
            copy(missed = missed) to lines
        }

        is ShadowBeat.Judged -> when (val verdict = beat.verdict) {
            ShadowVerdict.Same -> {
                val next = copy(compared + 1, same + 1, lag, diverged, missed, inLagEpisode = false)
                next to next.statsLine()
            }

            is ShadowVerdict.ConflateLag -> {
                val speak = !inLagEpisode
                val lines = if (speak) {
                    listOf(
                        ShadowLine(
                            false,
                            "shadow spine conflate lag at seq ${beat.seq}: " +
                                "${verdict.lower} — the CoT lane's lower bound, by design",
                        ),
                    )
                } else {
                    emptyList()
                }
                copy(compared + 1, same, lag + 1, diverged, missed, inLagEpisode = true) to lines
            }

            is ShadowVerdict.Diverged -> {
                val line = ShadowLine(
                    true,
                    "shadow spine DIVERGED at seq ${beat.seq}: " +
                        verdict.fields.joinToString("; ") { "${it.field}: spine=${it.spine} hub=${it.hub}" },
                )
                copy(compared + 1, same, lag, diverged + 1, missed, inLagEpisode = false) to listOf(line)
            }
        }
    }

    /** The stats line lands on every [STATS_LINE_EVERY]-th comparison — the counters it speaks are its OWN. */
    private fun statsLine(): List<ShadowLine> =
        if (compared % STATS_LINE_EVERY == 0) {
            listOf(
                ShadowLine(
                    false,
                    "shadow spine: $compared compared · $same same · $lag conflate-lag · " +
                        "$diverged diverged · $missed unpaired",
                ),
            )
        } else {
            emptyList()
        }
}
