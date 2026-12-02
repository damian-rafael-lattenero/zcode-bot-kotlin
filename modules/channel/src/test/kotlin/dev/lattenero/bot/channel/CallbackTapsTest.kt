package dev.lattenero.bot.channel

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The bot's configured owner — the taps the suite sends come from him. */
private const val OWNER = 7L

/**
 * The tap vocabulary's reply contract, ON the dispatcher (KeyboardsTest
 * pins the pure table, BotCommandsTest the t: re-bind): the F17 pair
 * (intr:/qgo:), the ☢️ pair and the 💀 hard stop — every tap arrives as
 * the owner's typed words (R5's table) and answers its own promise. The
 * OLD CoT block tap (cb:) reaches the dispatcher only to answer the
 * RETIRED note honestly — the transcript feed carries the blocks as
 * their own messages now.
 */
class CallbackTapsTest {

    private class FakeOps : ChannelOps {
        var available = true
        val queries = mutableListOf<ChannelQuery>()
        val answers = mutableMapOf<String, String>()

        override suspend fun query(query: ChannelQuery): QueryAnswer {
            queries.add(query)
            if (!available) return QueryAnswer.Unavailable
            return answers[queryKind(query)]?.let { QueryAnswer.Ok(it) }
                ?: QueryAnswer.Failed("internal", "no canned answer")
        }

        override suspend fun sendInbound(
            text: String,
            messageId: String,
            receivedAt: Long,
            attachments: List<InboundAttachment>,
        ) = InboundReceipt.FIRED

        override suspend fun sendInboundAwait(
            text: String,
            messageId: String,
            receivedAt: Long,
            bindTaskId: String?,
        ) = InboundAnswer.Answered(duplicate = false, replies = emptyList())

        /** A tiny real queue: the tap's take/re-enqueue law is pinned on real entries. */
        val queue = mutableListOf<QueuedText>()
        val steered = mutableListOf<Pair<String, String>>()
        var steerAnswer: SteerAnswer = SteerAnswer.Delivered

        override suspend fun enqueueInbound(text: String, messageId: String, receivedAt: Long): Int {
            queue.add(QueuedText(text, messageId, receivedAt))
            return queue.size
        }

        override suspend fun queueTake(messageId: String): QueuedText? =
            queue.firstOrNull { it.messageId == messageId }?.also { queue.remove(it) }

        override suspend fun steer(taskId: String, text: String): SteerAnswer {
            steered.add(taskId to text)
            return steerAnswer
        }

        /** The native hard steer's recorder — a ⚡ tap must land HERE, not on steer/stop. */
        val hardSteered = mutableListOf<Pair<String, String>>()
        var hardSteerAnswer: SteerAnswer = SteerAnswer.Delivered
        var speaksHardSteer = false

        override suspend fun hardSteer(taskId: String, text: String): SteerAnswer {
            hardSteered.add(taskId to text)
            return hardSteerAnswer
        }

        override fun supportsHardSteer(): Boolean = speaksHardSteer

        override suspend fun subscribe(taskId: String, workspacePath: String) {}
    }

    private val status = """
        {"bot":{"id":"daemon-local","enabled":true},
         "context":{"workspacePath":"/Users/damian/Projects/app","activeTaskId":"task-77","mode":"task"}}
    """.trimIndent()

    private fun commands(
        o: FakeOps,
        hub: LiveHub = LiveHub(),
        resets: suspend () -> String = { "ladder ok" },
    ): BotCommands = BotCommands(
        ops = o,
        hub = hub,
        daemonReset = resets,
        ownerUserId = { OWNER },
        clock = { 1_000_000L },
        history = object : TasksHistory {
            override suspend fun ctxTasks(limit: Int) = emptyList<TaskRow>()
            override suspend fun modelSelection(sid: String): ModelSel? = null
            override suspend fun freshestTask(workspacePath: String): TaskRow? = null
            override suspend fun taskAlive(sid: String) = true
        },
    )

    /** A hub carrying one OPEN dispatch lane — the per-lane demote's target. */
    private suspend fun hubWithLane(toolId: String): LiveHub {
        val hub = LiveHub()
        hub.apply(
            ServerFrame.StreamEvent(
                taskId = "task-77",
                seq = 1,
                at = 1_000_000L,
                event = buildJsonObject {
                    put("type", "tool_call")
                    put("toolId", toolId)
                    put("toolName", "Agent")
                },
            ),
            1_000_000L,
        )
        return hub
    }

    @Test
    fun theBlockTapRoutesToTheRegistryTheUnwiredAnswersHonestly() = runBlocking {
        val hub = LiveHub()
        val o = FakeOps()
        // THE WIRED TAP (2/11): cb:<id> goes to the publisher's registry —
        // the toggle expands/folds IN PLACE and answers null (the edit IS
        // the feedback: no message, the chat's order untouched)
        val toggled = mutableListOf<Int>()
        val cmds = BotCommands(
            ops = o,
            hub = hub,
            daemonReset = { "ladder ok" },
            ownerUserId = { OWNER },
            clock = { 1_000_000L },
            blockTaps = CoTTaps { id ->
                toggled.add(id)
                null
            },
        )
        assertEquals(null, cmds.onCallback("cb:7", 1L, OWNER), "a working tap is silent")
        assertEquals(listOf(7), toggled)
        assertTrue(o.queries.isEmpty(), "the tap never touches the channel")
        // the UNWIRED tap (a stale button, a bot restart): the honest note
        val bare = BotCommands(
            ops = o,
            hub = LiveHub(),
            daemonReset = { "ladder ok" },
            ownerUserId = { OWNER },
            clock = { 1_000_000L },
        )
        val reply = bare.onCallback("cb:1", 2L, OWNER)!!
        assertTrue("button belongs to another turn" in reply.text)
        assertTrue(o.queries.isEmpty())
        // one block sealed in the hub: the tap never touches it (the
        // registry is the publisher's world, the hub is the stream's)
        hub.apply(
            ServerFrame.StreamEvent(
                "task-9",
                1,
                100L,
                buildJsonObject {
                    put("type", "agent_thought_chunk")
                    put("content", "x".repeat(3000))
                },
            ),
            100L,
        )
        assertEquals("x".repeat(3000), hub.peek()!!.cotBlocks[0])
    }
    @Test
    fun thePushTapStopsTheTurnAndPromisesTheFire() = runBlocking {
        val o = FakeOps().apply {
            answers["botStatus"] = status
            answers["stop"] = """{"stopped":["task-77"]}"""
        }
        val reply = commands(o).onCallback("intr:task-77", 1L, OWNER)!!
        assertEquals("⚡ Interrupted — your message goes in now.", reply.text)
        assertEquals(
            listOf<ChannelQuery>(ChannelQuery.Stop("task-77")),
            o.queries,
            "the push IS the stop — the drain fires the parked text",
        )
    }

    @Test
    fun aRefusedPushPointsAtTheHardWay() = runBlocking {
        val o = FakeOps().apply { answers["botStatus"] = status } // no canned stop -> Failed
        val reply = commands(o).onCallback("intr:task-77", 2L, OWNER)!!
        assertTrue("⚠️ Could not interrupt (internal)" in reply.text, reply.text)
        assertTrue("/stop go is the hard door" in reply.text)
    }

    @Test
    fun theHardPushTapHardSteersTheParkedText(): Unit = runBlocking {
        // the native interrupt: the parked text leaves the F17 queue and rides
        // the steer frame with requestedDelivery=interrupt — no Stop at all,
        // so a running tool no longer delays it
        val o = FakeOps().apply {
            answers["botStatus"] = status
            speaksHardSteer = true
        }
        o.enqueueInbound("try redis", "tg-3", 1_000L)
        val reply = assertNotNull(commands(o).onCallback("intr:task-77:3", 1L, OWNER))
        assertTrue("Hard steer" in reply.text, reply.text)
        assertEquals(listOf("task-77" to "try redis"), o.hardSteered, "the ⚡ tap IS the interrupt delivery")
        assertTrue(o.queue.isEmpty(), "the text LEFT the queue — the fork holds it now")
        assertTrue(o.queries.isEmpty(), "the native hard steer never stops the turn")
    }

    @Test
    fun aRejectedHardSteerPutsTheTextBackAndCutsTheTurn(): Unit = runBlocking {
        // the honest fallback: the fork refused the hard steer — the text goes
        // back to the queue and the historical door cuts the turn instead
        val o = FakeOps().apply {
            answers["botStatus"] = status
            answers["stop"] = """{"stopped":["task-77"]}"""
            speaksHardSteer = true
            hardSteerAnswer = SteerAnswer.Failed("internal", "no target")
        }
        o.enqueueInbound("try redis", "tg-3", 1_000L)
        val reply = assertNotNull(commands(o).onCallback("intr:task-77:3", 2L, OWNER))
        assertTrue("hard steer was refused (internal)" in reply.text, reply.text)
        assertEquals(1, o.queue.size, "the tap never loses the text")
        assertEquals(listOf<ChannelQuery>(ChannelQuery.Stop("task-77")), o.queries)
    }

    @Test
    fun anOldHostWithoutTheCapFallsBackToTheStopAndKeepsTheTextQueued(): Unit = runBlocking {
        // no «steer:interrupt» cap: the field is NEVER sent (an old host would
        // guide silently) — the stop+drain door stays in charge
        val o = FakeOps().apply {
            answers["botStatus"] = status
            answers["stop"] = """{"stopped":["task-77"]}"""
        }
        o.enqueueInbound("try redis", "tg-3", 1_000L)
        val reply = assertNotNull(commands(o).onCallback("intr:task-77:3", 3L, OWNER))
        assertTrue("no native hard steer" in reply.text, reply.text)
        assertTrue(o.hardSteered.isEmpty(), "an un-advertised field never rides the wire")
        assertEquals(1, o.queue.size, "the text stayed queued for the turn-end drain")
        assertEquals(listOf<ChannelQuery>(ChannelQuery.Stop("task-77")), o.queries)
    }

    @Test
    fun aGoneParkedTextIsHonestAndNothingFlies(): Unit = runBlocking {
        val o = FakeOps().apply {
            answers["botStatus"] = status
            speaksHardSteer = true
        }
        val reply = assertNotNull(commands(o).onCallback("intr:task-77:9", 4L, OWNER))
        assertTrue("Gone" in reply.text, reply.text)
        assertTrue(o.hardSteered.isEmpty(), "nothing to steer — the drain took the text first")
        assertTrue(o.queries.isEmpty(), "the turn is not cut for a text that already fired")
    }

    @Test
    fun aDownChannelOnTheHardSteerPutsTheTextBack(): Unit = runBlocking {
        val o = FakeOps().apply {
            answers["botStatus"] = status
            speaksHardSteer = true
            hardSteerAnswer = SteerAnswer.Unavailable
        }
        o.enqueueInbound("try redis", "tg-3", 1_000L)
        val reply = assertNotNull(commands(o).onCallback("intr:task-77:3", 5L, OWNER))
        assertTrue("📡" in reply.text, reply.text)
        assertTrue("went back to the queue" in reply.text, reply.text)
        assertEquals(1, o.queue.size, "a tap never loses the text")
    }

    @Test
    fun theOldCardShapeKeepsTheStopOnlyPush(): Unit = runBlocking {
        // a card printed before the hard-steer law: `intr:<sid>` carries no
        // parked id — nothing to steer, the Stop+drain stays
        val o = FakeOps().apply {
            answers["botStatus"] = status
            answers["stop"] = """{"stopped":["task-77"]}"""
            speaksHardSteer = true
        }
        val reply = assertNotNull(commands(o).onCallback("intr:task-77", 6L, OWNER))
        assertEquals("⚡ Interrupted — your message goes in now.", reply.text)
        assertTrue(o.hardSteered.isEmpty(), "an old card carries no parked identity")
        assertEquals(listOf<ChannelQuery>(ChannelQuery.Stop("task-77")), o.queries)
    }

    @Test
    fun theQueueTapStaysTheSoftSteerEvenWhenHardIsAvailable(): Unit = runBlocking {
        // ⏳ is the guide by contract: it waits for the tool boundary and NEVER
        // cuts, even on a fork that speaks the native hard steer
        val o = FakeOps().apply {
            answers["botStatus"] = status
            speaksHardSteer = true
        }
        o.enqueueInbound("try redis", "tg-3", 1_000L)
        val reply = assertNotNull(commands(o).onCallback("qgo:task-77:3", 3L, OWNER))
        assertTrue("Queued as a steer" in reply.text, reply.text)
        assertEquals(listOf("task-77" to "try redis"), o.steered, "the tap IS the guide frame")
        assertTrue(o.hardSteered.isEmpty(), "⏳ must never cut the step")
        assertTrue(o.queue.isEmpty(), "the text LEFT the queue — the fork holds it now")
    }

    @Test
    fun theEnqueueTapSteersTheParkedTextIntoTheRunningTurn() = runBlocking {
        val o = FakeOps().apply { answers["botStatus"] = status }
        o.enqueueInbound("try redis", "tg-3", 1_000L)
        val reply = commands(o).onCallback("qgo:task-77:3", 3L, OWNER)!!
        assertTrue("Queued as a steer" in reply.text, reply.text)
        assertEquals(listOf("task-77" to "try redis"), o.steered, "the tap IS the steer frame")
        assertTrue(o.queue.isEmpty(), "the text LEFT the queue — the fork holds it now")
    }

    @Test
    fun theEnqueueTapOnADownChannelPutsTheTextBack() = runBlocking {
        val o = FakeOps().apply {
            answers["botStatus"] = status
            steerAnswer = SteerAnswer.Unavailable
        }
        o.enqueueInbound("try redis", "tg-3", 1_000L)
        val reply = commands(o).onCallback("qgo:task-77:3", 3L, OWNER)!!
        assertTrue("📡" in reply.text, reply.text)
        assertTrue("went back to the queue" in reply.text, reply.text)
        assertEquals(1, o.queue.size, "a tap never loses the text — it went back to the queue")
        assertTrue(o.steered.isNotEmpty(), "the steer was attempted before the honest degrade")
    }

    @Test
    fun theEnqueueTapOnADrainedTextAnswersHonestly() = runBlocking {
        val o = FakeOps().apply { answers["botStatus"] = status }
        val reply = commands(o).onCallback("qgo:task-77:3", 3L, OWNER)!!
        assertTrue("Gone" in reply.text, reply.text)
        assertTrue(o.steered.isEmpty(), "nothing to steer — the drain took the text first")
    }

    @Test
    fun anOldShapeEnqueueTapAsksForANewMessage() = runBlocking {
        val o = FakeOps().apply { answers["botStatus"] = status }
        // a card printed before the soft-steer law: data without the parked id
        val reply = commands(o).onCallback("qgo:task-77", 3L, OWNER)!!
        assertTrue("older version" in reply.text, reply.text)
        assertTrue(o.steered.isEmpty(), "nothing flies without the text's identity")
    }

    @Test
    fun theBackgroundTapSendsTheDemote() = runBlocking {
        val o = FakeOps().apply { answers["backgroundTurn"] = """{"backgrounded":["task-77"]}""" }
        val reply = commands(o).onCallback("bgd:task-77", 1L, OWNER)!!
        assertEquals("🌙 In the background — it keeps running and the result arrives when it ends.", reply.text)
        assertEquals(
            listOf<ChannelQuery>(ChannelQuery.BackgroundTurn("task-77")),
            o.queries,
            "the demote IS the backgroundTurn query — the turn keeps running, nothing aborted",
        )
    }

    @Test
    fun theBackgroundTapOnIdleAnswersHonestly() = runBlocking {
        // the fork's noop: nothing running (or the target changed) — the
        // empty `backgrounded` is the honest «nothing to demote»
        val o = FakeOps().apply { answers["backgroundTurn"] = """{"backgrounded":[]}""" }
        val reply = commands(o).onCallback("bgd:task-77", 1L, OWNER)!!
        assertEquals("🌙 Nothing to move to the background — the conversation has no turn running now.", reply.text)
    }

    @Test
    fun theBackgroundTapOnADownChannelSaysSo() = runBlocking {
        val o = FakeOps().apply { available = false }
        val reply = commands(o).onCallback("bgd:task-77", 1L, OWNER)!!
        assertEquals(BotCommands.DEGRADED, reply.text)
        assertEquals(listOf<ChannelQuery>(ChannelQuery.BackgroundTurn("task-77")), o.queries)
    }

    @Test
    fun theLaneBackgroundTapSendsTheToolCallDemote() = runBlocking {
        // the 🌙 BESIDE a lane (bgc:): ONE Agent tool call goes to the
        // background — the parent session plus the tool call's own id
        val o = FakeOps().apply {
            answers["backgroundToolCall"] = """{"backgrounded":["toolu_dispatch1"]}"""
        }
        val reply = commands(o, hubWithLane("toolu_dispatch1"))
            .onCallback("bgc:toolu_dispatch1", 1L, OWNER)!!
        assertEquals("🌙 «Agent» moved to the background — it keeps running and the result arrives when it ends.", reply.text)
        assertEquals(
            listOf<ChannelQuery>(ChannelQuery.BackgroundToolCall("task-77", "toolu_dispatch1")),
            o.queries,
            "the lane demote names the parent session AND the Agent tool call — nothing aborted",
        )
    }

    @Test
    fun theLaneBackgroundTapOnTheForksNoopAnswersHonestly() = runBlocking {
        // guard.stopTargetChanged: the lane or its target moved under the
        // tap — the fork's empty `backgrounded` is the honest «nothing»
        val o = FakeOps().apply {
            answers["backgroundToolCall"] = """{"backgrounded":[],"reasonCode":"guard.stopTargetChanged"}"""
        }
        val reply = commands(o, hubWithLane("toolu_dispatch1"))
            .onCallback("bgc:toolu_dispatch1", 1L, OWNER)!!
        assertEquals("🌙 Nothing to move to the background — «Agent» no longer runs in the foreground.", reply.text)
    }

    @Test
    fun theLaneBackgroundTapWithoutARunningLaneIsHonestGone() = runBlocking {
        val o = FakeOps()
        val reply = commands(o).onCallback("bgc:toolu_gone", 1L, OWNER)!!
        assertEquals("🌙 That agent is no longer running in the foreground.", reply.text)
        assertTrue(o.queries.isEmpty(), "no lane answers the tail — nothing flies to the channel")
    }

    @Test
    fun theLaneBackgroundTapIsNeverDestructive() {
        // the per-lane demote aborts nothing (the child keeps running and
        // its result still arrives) — it stays OUT of the owner gate's
        // destructive vocabulary, exactly like bgd:
        assertFalse(isDestructiveTap("bgc:toolu_dispatch1"), "the lane demote is inert, not destructive")
    }

    @Test
    fun theConfirmTapRunsTheWholeLadderThroughTheTable() = runBlocking {
        val o = FakeOps().apply { answers["botStatus"] = status }
        var runs = 0
        val reply = commands(o, resets = { runs += 1; "2 stopped, app booted" })
            .onCallback("nuc:go", 4L, OWNER)!!
        assertEquals(1, runs)
        assertTrue(reply.text.startsWith("☢️ Nuclear go — 2 stopped, app booted"), reply.text)
    }

    @Test
    fun theCancelTapTouchesNothing() = runBlocking {
        val o = FakeOps().apply { answers["botStatus"] = status }
        var runs = 0
        val reply = commands(o, resets = { runs += 1; "never" }).onCallback("nuc:no", 5L, OWNER)!!
        assertEquals("🙅 Cancelled — nothing was touched.", reply.text)
        assertEquals(0, runs)
        assertTrue(o.queries.isEmpty())
    }

    @Test
    fun theSkullTapIsTheHardAll() = runBlocking {
        val o = FakeOps().apply {
            answers["botStatus"] = status
            answers["stopAll"] = """{"stopped":["task-77","task-02"]}"""
        }
        val reply = commands(o).onCallback("stop:go", 6L, OWNER)!!
        assertEquals("💀 Hard stop: 2 run(s) stopped — every active task's turn.", reply.text)
        assertTrue(o.queries.any { it is ChannelQuery.StopAll })
    }

    @Test
    fun aSecondNuclearWhileOneRunsIsRefusedInFlight() = runBlocking {
        // the 08:42 lesson: the button stays on screen ~40s and impatience is
        // indistinguishable from a loop — one ladder at a time, honestly refused
        val o = FakeOps().apply { answers["botStatus"] = status }
        val bc = commands(o, resets = {
            kotlinx.coroutines.delay(100)
            "slow ladder"
        })
        val first = async { bc.handle("/nuclear go", 7L) }
        kotlinx.coroutines.delay(20)
        val second = bc.handle("/nuclear go", 8L)!!
        val one = first.await()!!
        assertTrue(one.text.contains("slow ladder"), one.text)
        assertEquals("☢️ A nuclear run is already going — wait for the summary before launching another.", second.text)
        // the gate LIFTS when the ladder ends: a third trigger runs again
        val third = bc.handle("/nuclear go", 9L)!!
        assertTrue(third.text.contains("slow ladder"), third.text)
    }

    @Test
    fun thePagerTapsReachTheRegistryAndAnUnwiredOneAnswersTheMiss() = runBlocking {
        val calls = mutableListOf<String>()
        val taps = object : BoxTaps {
            override suspend fun open(registryId: Int, page: Int): String? {
                calls += "open:$registryId:$page"
                return null
            }

            override suspend fun fold(registryId: Int): String? {
                calls += "fold:$registryId"
                return null
            }
        }
        val wired = BotCommands(
            ops = FakeOps(),
            hub = LiveHub(),
            daemonReset = { "" },
            ownerUserId = { OWNER },
            clock = { 1L },
            boxTaps = taps,
        )
        kotlin.test.assertNull(wired.onCallback("bp:7:2", 1L, OWNER))
        kotlin.test.assertNull(wired.onCallback("bf:7", 2L, OWNER))
        assertEquals(listOf("open:7:2", "fold:7"), calls)

        val bare = BotCommands(
            ops = FakeOps(),
            hub = LiveHub(),
            daemonReset = { "" },
            clock = { 1L },
            ownerUserId = { OWNER },
        )
        assertEquals(BoxTaps.MISS, bare.onCallback("bp:7:0", 3L, OWNER)!!.text)
        assertEquals(BoxTaps.MISS, bare.onCallback("bf:7", 4L, OWNER)!!.text)
    }

    @Test
    fun thePngTapRunsTheShotEdgeAndAnUnwiredOneAnswersTheMiss() = runBlocking {
        val fired = mutableListOf<Int>()
        val wired = BotCommands(
            ops = FakeOps(),
            hub = LiveHub(),
            daemonReset = { "" },
            ownerUserId = { OWNER },
            clock = { 1L },
            png = { id -> fired.add(id); null },
        )
        // a working tap answers NO text: the photo IS the feedback
        kotlin.test.assertNull(wired.onCallback("png:9", 1L, OWNER))
        assertEquals(listOf(9), fired)
        // a render/upload miss speaks its own words
        val failing = BotCommands(
            ops = FakeOps(),
            hub = LiveHub(),
            daemonReset = { "" },
            ownerUserId = { OWNER },
            clock = { 1L },
            png = { "📡 did not fly" },
        )
        assertEquals("📡 did not fly", failing.onCallback("png:9", 2L, OWNER)!!.text)
        // unwired or unparseable ids answer the honest registry miss
        val bare = BotCommands(
            ops = FakeOps(),
            hub = LiveHub(),
            daemonReset = { "" },
            clock = { 1L },
            ownerUserId = { OWNER },
        )
        assertEquals(PngShots.MISS, bare.onCallback("png:9", 3L, OWNER)!!.text)
        assertEquals(PngShots.MISS, wired.onCallback("png:x", 4L, OWNER)!!.text)
    }
}
