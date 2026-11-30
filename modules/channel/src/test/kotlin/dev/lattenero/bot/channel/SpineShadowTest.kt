package dev.lattenero.bot.channel

import io.kotest.property.Arb
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.flatMap
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * THE SHADOW SPINE'S LAWS (B4): the verdict ADT's own algebra, the
 * mixed-burst parity through BOTH paths (the hub's fold vs the staged
 * spine over the hub's receipts), a forced divergence caught and
 * classified, and the knob-off identity (the untapped hub folds
 * byte-identical states).
 */
class SpineShadowTest {

    // ── the verdict laws ─────────────────────────────────────────────────

    /** L1 — reflexivity: a state against itself is Same, always. */
    @Test
    fun reflexivityAStateAgainstItselfIsSame(): Unit = runTest {
        checkAll(Arb.list(renderEventArb(), 0..40)) { events ->
            val s = stateOf(events)
            assertEquals(ShadowVerdict.Same, compareStates(s, s))
        }
    }

    /**
     * L2 — the conflate honesty: extra THOUGHT deltas folded into the hub
     * side only (inserted before the burst's last event — a conflate drop
     * is always from the buffered past) never read as Diverged: Same or
     * ConflateLag, nothing else. THE LAW THE UNIT NAMES: the thinking in
     * the shadow is a lower bound, not a bug.
     */
    @Test
    fun extraHubThoughtsNeverDiverge(): Unit = runTest {
        checkAll(Arb.list(renderEventArb(), 1..40), Arb.int(1..6), Arb.int(1..9999)) { events, extra, salt ->
            val spine = stateOf(events)
            val hub = stateOf(insertBeforeLast(events, extraThoughts(extra, salt)))
            val verdict = compareStates(checkNotNull(spine), checkNotNull(hub))
            assertTrue(
                verdict is ShadowVerdict.Same || verdict is ShadowVerdict.ConflateLag,
                "extra hub thoughts produced $verdict",
            )
        }
    }

    /**
     * L2's twin — the exact lane NEVER conflates: extra ANSWER deltas in
     * the hub side must read Diverged (the exact lane's own honesty: a
     * dropped answer word would be a real loss, and the verdict says so).
     */
    @Test
    fun extraHubAnswersAlwaysDiverge(): Unit = runTest {
        checkAll(Arb.list(renderEventArb(), 1..40), Arb.int(1..4), Arb.int(1..9999)) { events, extra, salt ->
            val spine = stateOf(events)
            val hub = stateOf(insertBeforeLast(events, extraAnswers(extra, salt)))
            val verdict = compareStates(checkNotNull(spine), checkNotNull(hub))
            assertTrue(verdict is ShadowVerdict.Diverged, "extra hub answers produced $verdict")
            assertTrue(verdict.fields.any { it.field == "answerChars" })
        }
    }

    /**
     * L3 — totality with a name: any non-thinking mutation on the hub side
     * diverges, and the verdict NAMES the field (the unit's "which field,
     * spine value vs hub value").
     */
    @Test
    fun aMutatedExactFieldIsCaughtAndNamed(): Unit = runTest {
        checkAll(Arb.list(renderEventArb(), 1..40), exactMutationArb()) { events, (name, mutate) ->
            val spine = checkNotNull(stateOf(events))
            val hub = mutate(spine)
            val verdict = compareStates(spine, hub)
            assertIs<ShadowVerdict.Diverged>(verdict)
            assertTrue(verdict.fields.any { it.field == name }, "mutation of $name read $verdict")
        }
    }

    /**
     * THE REORDER's HONESTY (the design's own note): a phase difference
     * with every thinking value equal is the merged burst's lane reorder —
     * it diverges, never masquerades as conflate lag.
     */
    @Test
    fun aPhaseOnlyDifferenceIsDivergenceNotConflateLag(): Unit = runTest {
        val state = checkNotNull(
            stateOf(
                listOf(
                    RenderEvent.Started(TASK, 10, 1_000, 2_000),
                    RenderEvent.Thought(TASK, 20, 1_050, 2_050, "pensando mucho", null),
                    RenderEvent.ToolOpen(TASK, 30, 1_100, 2_100, openCall("t1", "shell"), final = true),
                ),
            ),
        )
        val reordered = state.copy(phase = TurnPhase.Writing("Bash", "t1", 3, 12, 1_060))
        val verdict = compareStates(reordered, state)
        assertIs<ShadowVerdict.Diverged>(verdict)
        assertEquals(listOf("phase"), verdict.fields.map { it.field })
    }

    // ── the soak's voice (the folded stats) ──────────────────────────────

    /** A Diverged beat speaks a LOUD line naming the field. */
    @Test
    fun aDivergedBeatSpeaksALoudNamedLine() {
        val (stats, lines) = ShadowStats().step(
            ShadowBeat.Judged(1, ShadowVerdict.Diverged(listOf(FieldDiff("doneTools", "0", "1")))),
        )
        val line = lines.single()
        assertTrue(line.loud)
        assertTrue("doneTools" in line.text)
        assertEquals(1, stats.diverged)
    }

    /** ConflateLag speaks ONCE per episode, then counts silently. */
    @Test
    fun conflateLagSpeaksOncePerEpisode() {
        val lag = ShadowVerdict.ConflateLag(listOf("thoughtChars"))
        val first = ShadowStats().step(ShadowBeat.Judged(1, lag))
        assertEquals(1, first.second.size, "the episode's first conflate lag speaks")
        val second = first.first.step(ShadowBeat.Judged(2, lag))
        assertEquals(0, second.second.size, "the episode's second conflate lag stays silent")
        assertTrue(second.first.inLagEpisode)
    }

    /** The stats line lands on the 200th comparison, with the real counters. */
    @Test
    fun theStatsLineLandsEvery200Comparisons() {
        val beats = (1L..200L).map { ShadowBeat.Judged(it, ShadowVerdict.Same) }
        val (_, lastLines) = beats.fold(ShadowStats() to emptyList<ShadowLine>()) { acc, beat ->
            val (next, lines) = acc.first.step(beat)
            next to lines
        }
        assertEquals(1, lastLines.size)
        assertTrue("200 compared" in lastLines.single().text)
        assertTrue("200 same" in lastLines.single().text)
    }

    // ── the mixed burst through BOTH paths ───────────────────────────────

    /**
     * THE PARITY BURST (the unit's proof): one mixed turn — Started,
     * thoughts, a tool's open/run/close, the answer, the seal — folded by
     * the tapped hub and simultaneously through the staged spine over the
     * hub's receipts. With the fold keeping up (one frame drained before
     * the next), every pair reads Same: the production fold and the staged
     * composition agree, event by event.
     */
    @Test
    fun theMixedBurstJudgesSameThroughBothPaths(): Unit = runTest {
        val accepted = MutableSharedFlow<AcceptedFrame>(extraBufferCapacity = 64)
        val hub = LiveHub(shadowTap = accepted::tryEmit)
        val beats = mutableListOf<ShadowBeat>()
        val job = backgroundScope.launch {
            SpineShadow(accepted).beats().collect { beats.add(it) }
        }
        testScheduler.runCurrent() // the collector is subscribed
        burstFrames().forEach { frame ->
            hub.apply(frame, nowMs = NOW_MS)
            testScheduler.runCurrent() // the fold keeps up: one frame drained before the next
        }
        assertEquals(8, beats.size, "one judgement per frame: $beats")
        assertEquals(8, beats.count { it is ShadowBeat.Judged && it.verdict == ShadowVerdict.Same })
        job.cancel()
    }

    /** The forced divergence, caught and classified BY THE PURE COMPARATOR. */
    @Test
    fun aForcedDivergenceIsJudgedAndNamed(): Unit = runTest {
        val spine = checkNotNull(stateOf(burstEvents()))
        val hub = spine.copy(doneTools = spine.doneTools + 1) // the fold lost a close: doneTools drifts
        val verdict = compareStates(spine, hub)
        assertIs<ShadowVerdict.Diverged>(verdict)
        assertEquals(listOf("doneTools"), verdict.fields.map { it.field })
        assertEquals("1", verdict.fields.single().spine)
        assertEquals("2", verdict.fields.single().hub)
    }

    // ── THE KNOB OFF = ZERO SHADOW WORK ──────────────────────────────────

    /**
     * The untapped hub (the knob-off construction, the default) folds
     * byte-identical states to the tapped one: the tap is a null check,
     * the fold path untouched. Nothing shadow exists to observe — no flow,
     * no collector, no verdicts.
     */
    @Test
    fun theUntappedHubFoldsIdenticalStates(): Unit = runTest {
        val untapped = LiveHub()
        val tapped = LiveHub(shadowTap = {})
        burstFrames().forEach { frame ->
            untapped.apply(frame, nowMs = NOW_MS)
            tapped.apply(frame, nowMs = NOW_MS)
        }
        assertEquals(tapped.peek(), untapped.peek(), "the tap changed the fold: the knob-off hub must be byte-identical")
    }

    // ── the generators: states come from the REAL reducer ────────────────

    private val TASK = "task-shadow"
    private val NOW_MS = 2_000L

    private val DELTAS = listOf("pensando ", "hola mundo ", "----", "x", "segunda frase. ", "el trap de la semana ")

    private val TOOL_IDS = listOf("t1", "t2", "t3")

    /** One random render event of the mixed turn's vocabulary (seq/stamps renumbered in [stateOf]). */
    private fun renderEventArb(): Arb<RenderEvent> = Arb.int(0..4).flatMap { kind ->
        when (kind) {
            0 -> Arb.of(DELTAS).map { delta -> RenderEvent.Thought(TASK, 0L, 0L, 0L, delta, null) }
            1 -> Arb.of(DELTAS).map { delta -> RenderEvent.Answering(TASK, 0L, 0L, 0L, delta) }
            2 -> Arb.of(TOOL_IDS).flatMap { toolId ->
                Arb.of(DELTAS).map { delta -> RenderEvent.ToolOpen(TASK, 0L, 0L, 0L, openCall(toolId, delta), final = true) }
            }

            3 -> Arb.of(TOOL_IDS).map { toolId -> RenderEvent.ToolClose(TASK, 0L, 0L, 0L, closedCall(toolId)) }
            else -> Arb.constant(RenderEvent.Sealed(TASK, 0L, 0L, 0L, stopReason = "end_turn", usageTokens = 10L, error = null))
        }
    }

    private fun openCall(toolId: String, delta: String) = ToolCall(
        toolId = toolId,
        name = "Bash",
        input = buildJsonObject { put("command", delta) },
        streamedLines = delta.length.coerceAtMost(9),
        isMcp = false,
    )

    private fun closedCall(toolId: String) = ToolCall(
        toolId = toolId,
        name = "Bash",
        streamedLines = 0,
        isMcp = false,
        status = "completed",
        outputLines = 2,
        output = "out one\nout two",
    )

    /**
     * The generated events folded by the PRODUCTION reducer — every state
     * is legal by construction. THE STAMPS ARE POSITION-STABLE: every turn
     * starts with a Started (seeded at a fixed stamp — the hub's inserted
     * extras can never move the seed), and the shared events renumber by a
     * counter that counts ONLY them — the hub's inserted extras (seq −1)
     * shift no shared stamp, exactly as the conflate drop law says: the
     * spine saw a subsequence of the SAME stamped deltas.
     */
    private fun stateOf(events: List<RenderEvent>): TurnLive? {
        var shared = 0
        return (listOf(RenderEvent.Started(TASK, 5L, 900L, 1_900L)) + events)
            .fold(RenderState.empty as TurnLive?) { acc, event ->
                val raw = (event as? RenderEvent.FromFrame)?.seq
                val stamped = if (raw == 0L) {
                    shared += 1
                    renumber(event, shared - 1)
                } else {
                    event
                }
                reduce(acc, stamped)
            }
    }

    private fun renumber(event: RenderEvent, index: Int): RenderEvent {
        val seq = (index + 1) * 10L
        val at = 1_000L + index * 50
        val now = NOW_MS + index * 50
        return when (event) {
            is RenderEvent.Thought -> event.copy(seq = seq, atMs = at, nowMs = now)
            is RenderEvent.Answering -> event.copy(seq = seq, atMs = at, nowMs = now)
            is RenderEvent.ToolOpen -> event.copy(seq = seq, atMs = at, nowMs = now)
            is RenderEvent.ToolClose -> event.copy(seq = seq, atMs = at, nowMs = now)
            is RenderEvent.Sealed -> event.copy(seq = seq, atMs = at, nowMs = now)
            is RenderEvent.Started -> event.copy(seq = seq, atMs = at, nowMs = now)
            else -> event
        }
    }

    /** The exact field mutations: each names itself, so the verdict must too. */
    private fun exactMutationArb(): Arb<Pair<String, (TurnLive) -> TurnLive>> = Arb.int(0..5).flatMap { kind ->
        Arb.int(1..9).map { n ->
            when (kind) {
                0 -> "doneTools" to { s: TurnLive -> s.copy(doneTools = s.doneTools + n) }
                1 -> "failedTools" to { s: TurnLive -> s.copy(failedTools = s.failedTools + n) }
                2 -> "answerChars" to { s: TurnLive -> s.copy(answerChars = s.answerChars + n) }
                3 -> "usageTokens" to { s: TurnLive -> s.copy(usageTokens = (s.usageTokens ?: 0) + n) }
                4 -> "answerTail" to { s: TurnLive -> s.copy(answerTail = s.answerTail + " appendido") }
                else -> "typedError" to { s: TurnLive -> s.copy(typedError = TypedErrorPill("boom")) }
            }
        }
    }

    /** Extra hub-side THOUGHT deltas — own stamps (seq −1), unique enough to clear the replay guards. */
    private fun extraThoughts(n: Int, salt: Int): List<RenderEvent> =
        (1..n).map {
            val stamp = 10_000L + salt * 100L + it * 10L
            RenderEvent.Thought(TASK, -1L, stamp, stamp, "pensando $salt-${it}a", null)
        }

    /** Extra hub-side ANSWER deltas — own stamps (seq −1); the exact lane never conflates, these must diverge. */
    private fun extraAnswers(n: Int, salt: Int): List<RenderEvent> =
        (1..n).map {
            val stamp = 10_000L + salt * 100L + it * 10L
            RenderEvent.Answering(TASK, -1L, stamp, stamp, "respuesta $salt-${it}b")
        }

    /** Each extra event at a generated position BEFORE the last event (the seal, when present, stays last). */
    private fun insertBeforeLast(events: List<RenderEvent>, extra: List<RenderEvent>): List<RenderEvent> {
        val out = events.toMutableList()
        extra.forEachIndexed { i, event ->
            val at = ((i * 31) + out.size / 2).coerceIn(0, out.size - 1)
            out.add(at, event)
        }
        return out
    }

    // ── the burst: wire-shaped frames through the hub's real gate ladder ──

    private fun burstFrames(): List<ServerFrame.StreamEvent> {
        var seq = 0L
        fun frame(type: String, vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>): ServerFrame.StreamEvent {
            seq += 1
            return ServerFrame.StreamEvent(
                taskId = TASK,
                seq = seq,
                at = 1_000L + seq * 10,
                event = buildJsonObject {
                    put("type", type)
                    fields.forEach { (k, v) -> put(k, v) }
                },
            )
        }
        return listOf(
            frame("task_run_started", "startedAt" to JsonPrimitive(999L)),
            frame("agent_thought_chunk", "content" to JsonPrimitive("pensando el diseño ")),
            frame("agent_thought_chunk", "content" to JsonPrimitive("y su prueba ")),
            frame("tool_call", "toolId" to JsonPrimitive("t9"), "toolName" to JsonPrimitive("Bash"), "input" to buildJsonObject { put("command", JsonPrimitive("gradlew test")) }),
            frame("agent_message_chunk", "content" to JsonPrimitive("la respuesta ")),
            frame("tool_call_update", "toolId" to JsonPrimitive("t9"), "toolName" to JsonPrimitive("Bash"), "status" to JsonPrimitive("in_progress")),
            frame("tool_call_update", "toolId" to JsonPrimitive("t9"), "status" to JsonPrimitive("completed"), "content" to JsonPrimitive("unout\nunout")),
            frame("task_complete", "stopReason" to JsonPrimitive("end_turn"), "usage" to buildJsonObject { put("totalTokens", 4242) }),
        )
    }

    /** The same burst as render events (the pure-side twin for the divergence test). */
    private fun burstEvents(): List<RenderEvent> {
        var now = NOW_MS
        return burstFrames().map { frame ->
            now += 50
            classifyFrame(frame, now)
        }
    }
}
