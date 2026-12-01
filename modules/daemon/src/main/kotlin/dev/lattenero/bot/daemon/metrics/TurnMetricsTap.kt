package dev.lattenero.bot.daemon.metrics

import dev.lattenero.bot.channel.ServerFrame
import dev.lattenero.bot.channel.decide
import kap.Behavior
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The turn tap (E2): the wiring hands it every stream frame the channel
 * delivers — the SAME real surfaces the bus producer reads (ADR-019's
 * lifecycle), this one only counts. The bus producer's own dedupe laws
 * port verbatim (each one tested):
 *
 * - a resubscribe burst re-emits `task_run_started` for the LIVE turn —
 *   the same fork turn or the same startedAt is the same turn, counted
 *   once;
 * - a burst replaying an ALREADY SEALED turn publishes nothing;
 * - a turn first WITNESSED at its own end (a subscription attached
 *   mid-flight) seals WITHOUT a duration — the counter counts it, the
 *   timer gets nothing (nothing invented).
 *
 * Built only when the facade measures; with the `metrics` knob off the
 * wiring never constructs it (the busTaps pattern — zero cost per frame).
 */
class TurnMetricsTap(
    private val metrics: Metrics,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {

    /**
     * A turn's identity marks — what the bus's TurnState/SealMark carry,
     * metrics only: the start stamp and the fork's own turn id.
     */
    private data class TurnMark(val startedAtMs: Long, val forkTurn: String?)

    /**
     * The tap's whole registry, one immutable value: a seal consults both maps
     * and a burst dedupes against both, so every frame is ONE atomic transform
     * (the `decide` step over kap's released `Behavior.getAndUpdate`). The
     * metric calls run AFTER it — never under a monitor (the bus-tap
     * invariant: no effect inside the decision).
     */
    private data class Marks(
        val live: HashMap<String, TurnMark> = HashMap(),
        val sealed: LinkedHashMap<String, TurnMark> = LinkedHashMap(),
    )

    private val marks = Behavior.of(Marks())

    fun onFrame(frame: ServerFrame.StreamEvent) {
        when ((frame.event["type"] as? JsonPrimitive)?.content) {
            RUN_STARTED -> onRunStarted(frame)
            COMPLETE, ERROR -> onSealed(frame)
            else -> Unit // the rest of the union is not turn material
        }
    }

    private fun onRunStarted(frame: ServerFrame.StreamEvent) {
        val eventStart = long(frame.event, "startedAt")?.takeIf { it > 0 }
        val forkTurn = str(frame.event, "turnId")
        val now = clockMs()
        val counted = marks.decide { state -> begin(state, frame, eventStart, forkTurn, now) }
        if (counted) metrics.turnStarted()
    }

    /** The pure begin decision: a burst of the live or sealed same turn counts nothing. */
    @Suppress("ReturnCount") // the two burst guards ARE the law
    private fun begin(
        state: Marks,
        frame: ServerFrame.StreamEvent,
        eventStart: Long?,
        forkTurn: String?,
        nowMs: Long,
    ): Pair<Marks, Boolean> {
        val existing = state.live[frame.taskId]
        if (existing != null) {
            // a resubscribe burst re-emits the live turn's frames — the
            // same fork turn or the same startedAt is the same turn
            if (sameTurn(existing, eventStart, forkTurn)) return state to false
        } else {
            // a burst replaying an ALREADY SEALED turn counts nothing
            val mark = state.sealed[frame.taskId]
            if (mark != null && sameTurn(mark, eventStart, forkTurn)) return state to false
        }
        val mark = TurnMark(eventStart ?: frame.at.takeIf { it > 0 } ?: nowMs, forkTurn)
        return state.copy(live = HashMap(state.live).apply { put(frame.taskId, mark) }) to true
    }

    private fun onSealed(frame: ServerFrame.StreamEvent) {
        val outcome = if ((frame.event["type"] as? JsonPrimitive)?.content == COMPLETE) {
            TurnOutcome.COMPLETED
        } else {
            TurnOutcome.FAILED
        }
        val eventStart = long(frame.event, "startedAt")?.takeIf { it > 0 }
        val forkTurn = str(frame.event, "turnId")
        val now = clockMs()
        val sealAt = frame.at.takeIf { it > 0 } ?: now
        val decision = marks.decide { state -> seal(state, frame.taskId, eventStart, forkTurn, sealAt) }
        if (decision is SealDecision.Sealed) {
            val duration = decision.startedAtMs?.let { start -> (sealAt - start).coerceAtLeast(0) }
            metrics.turnSealed(outcome, duration)
        }
    }

    /** The seal's decision: a replay of an already-sealed turn is silence. */
    private sealed interface SealDecision {
        data object Replay : SealDecision

        /** [startedAtMs] null = the turn was witnessed only at its end (no duration invented). */
        data class Sealed(val startedAtMs: Long?) : SealDecision
    }

    /** The pure seal decision: both maps move together, the FIFO cap included. */
    private fun seal(
        state: Marks,
        taskId: String,
        eventStart: Long?,
        forkTurn: String?,
        sealAt: Long,
    ): Pair<Marks, SealDecision> {
        val liveMark = state.live[taskId]
        // a terminal frame with NO live turn on an already-sealed task is
        // a burst replay — silence (a second seal would lie twice)
        if (liveMark == null && state.sealed.containsKey(taskId)) {
            return state to SealDecision.Replay
        }
        val mark = TurnMark(liveMark?.startedAtMs ?: eventStart ?: sealAt, forkTurn)
        val live = HashMap(state.live).apply { remove(taskId) }
        val sealed = LinkedHashMap(state.sealed).apply {
            put(taskId, mark)
            if (size > SEAL_CAP) remove(keys.first())
        }
        return state.copy(live = live, sealed = sealed) to SealDecision.Sealed(liveMark?.startedAtMs)
    }

    /** The bus's own turn-identity rule: the fork turn when present, else the start stamp. */
    private fun sameTurn(mark: TurnMark, eventStart: Long?, forkTurn: String?): Boolean =
        (forkTurn != null && forkTurn == mark.forkTurn) ||
            (eventStart != null && eventStart == mark.startedAtMs)

    private fun str(event: JsonObject, key: String): String? = (event[key] as? JsonPrimitive)?.content

    private fun long(event: JsonObject, key: String): Long? =
        (event[key] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()

    private companion object {
        const val RUN_STARTED = "task_run_started"
        const val COMPLETE = "task_complete"
        const val ERROR = "task_error"

        /** The sealed-turn memory — pruned FIFO, never unbounded (the bus's own cap). */
        const val SEAL_CAP = 512
    }
}
