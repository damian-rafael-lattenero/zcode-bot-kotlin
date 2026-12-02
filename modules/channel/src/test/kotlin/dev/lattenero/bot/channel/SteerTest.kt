package dev.lattenero.bot.channel

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * STEER (30/10): the RUNNING turn's redirection from the phone. The
 * frame's wire shape is pinned byte-exact (the fork's `steer` request —
 * additive; an old host refuses by NAME and the command speaks that
 * honestly), and the command's every outcome is pinned against a fake
 * ops: delivered on a running turn, the idle-truth, the old fork, the
 * down channel, the bare command.
 */
class SteerTest {

    /** The fake ops: steer recorded, verdict canned; the queries canned by kind. */
    private class FakeOps : ChannelOps {
        val steered = mutableListOf<Pair<String, String>>()
        var steerAnswer: SteerAnswer = SteerAnswer.Delivered
        var botStatusJson: String? = null
        var activeIds: List<String> = emptyList()

        override suspend fun query(query: ChannelQuery): QueryAnswer = when (query) {
            ChannelQuery.BotStatus -> botStatusJson?.let { QueryAnswer.Ok(it) } ?: QueryAnswer.Unavailable
            is ChannelQuery.ActiveTaskIds -> QueryAnswer.Ok(
                kotlinx.serialization.json.buildJsonArray {
                    activeIds.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
                }.toString(),
            )
            else -> QueryAnswer.Failed("internal", "no canned answer")
        }

        override suspend fun sendInbound(
            text: String,
            messageId: String,
            receivedAt: Long,
            attachments: List<InboundAttachment>,
        ) = InboundReceipt.UNAVAILABLE

        override suspend fun sendInboundAwait(
            text: String,
            messageId: String,
            receivedAt: Long,
            bindTaskId: String?,
        ) =
            InboundAnswer.Unavailable

        override suspend fun enqueueInbound(text: String, messageId: String, receivedAt: Long) = -1

        override suspend fun steer(taskId: String, text: String): SteerAnswer {
            steered.add(taskId to text)
            return steerAnswer
        }

        override suspend fun subscribe(taskId: String, workspacePath: String) {}
    }

    private val ws = "/Users/damian/Projects/app"

    /** A bound, ALIVE context pointing at task-77. */
    private val bound = """{"bot":{"id":"daemon-local","enabled":true},"context":{"workspacePath":"$ws","activeTaskId":"task-77","mode":"yolo"}}"""

    private fun ops(
        status: String? = bound,
        active: List<String> = listOf("task-77"),
    ) = FakeOps().apply {
        botStatusJson = status
        activeIds = active
    }

    private fun commands(o: ChannelOps): Pair<BotCommands, FakeOps> {
        val fake = o as FakeOps
        return BotCommands(
            ops = fake,
            hub = LiveHub(),
            daemonReset = { "noop" },
        ) to fake
    }

    // ---- the frame ----------------------------------------------------------

    @Test
    fun steerFrameRidesTheExactWireShape() {
        val line = encodeClient(ClientFrame.Steer("t7", "task-77", "usá redis"))
        val json = Json.parseToJsonElement(line).jsonObject
        assertEquals("steer", json["type"]!!.jsonPrimitive.content)
        assertEquals("t7", json["id"]!!.jsonPrimitive.content)
        assertEquals("task-77", json["taskId"]!!.jsonPrimitive.content)
        assertEquals("usá redis", json["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun theHardSteerFrameCarriesRequestedDeliveryInterrupt() {
        // the fork's native hard steer: the additive field names the delivery
        // (v4 sendText requestedDelivery=interrupt) — the text goes in AND the
        // current model step is cut, the SAME turn continuing with it
        val line = encodeClient(ClientFrame.Steer("t8", "task-77", "cortá y leé", SteerDelivery.INTERRUPT))
        val json = Json.parseToJsonElement(line).jsonObject
        assertEquals("steer", json["type"]?.jsonPrimitive?.content)
        assertEquals("t8", json["id"]?.jsonPrimitive?.content)
        assertEquals("task-77", json["taskId"]?.jsonPrimitive?.content)
        val delivery = assertNotNull(json["requestedDelivery"], "the hard steer must carry requestedDelivery")
        assertEquals("interrupt", delivery.jsonPrimitive.content)
        assertEquals("cortá y leé", json["text"]?.jsonPrimitive?.content)
    }

    @Test
    fun theSoftSteerFrameKeepsItsHistoricalByteShape() {
        // GUIDE is the default: the additive field never rides it, so an old
        // host sees exactly the frame it always saw
        val json = Json.parseToJsonElement(encodeClient(ClientFrame.Steer("t7", "task-77", "usá redis"))).jsonObject
        assertTrue("requestedDelivery" !in json, "the guide frame must not grow the field")
    }

    @Test
    fun hardSteerDescribeNamesTheDeliveryAndKeepsTheTextOutOfLogs() {
        val d = describe(ClientFrame.Steer("t1", "task-77", "una orden larga del dueño", SteerDelivery.INTERRUPT))
        assertTrue("delivery=interrupt" in d, d)
        assertTrue("una orden" !in d)
        assertTrue("chars" in d)
    }

    @Test
    fun steerDescribeKeepsTheTextOutOfLogs() {
        val d = describe(ClientFrame.Steer("t1", "task-77", "una orden larga del dueño"))
        assertTrue("una orden" !in d)
        assertTrue("chars" in d)
    }

    // ---- the command --------------------------------------------------------

    @Test
    fun steerOnARunningTurnDeliversIntoTheLiveTurn() = runBlocking {
        val (bc, fake) = commands(ops(active = listOf("task-77")))
        val reply = bc.handle("/steer cambiá el enfoque a la API", 1L)!!
        assertEquals("task-77" to "cambiá el enfoque a la API", fake.steered.single())
        assertTrue("Steer delivered" in reply.text, reply.text)
        assertTrue("INSIDE the running turn" in reply.text)
    }

    @Test
    fun steerOnAnIdleConversationSpeaksTheTruth() = runBlocking {
        val (bc, _) = commands(ops(active = emptyList()))
        val reply = bc.handle("/steer arrancá por la config", 2L)!!
        assertTrue("had no turn running" in reply.text, reply.text)
    }

    @Test
    fun whenASubagentIsPinnedTheSteerGoesToTheChild() = runBlocking {
        // the owner attached a child (👁) — the turn in front is the CHILD's
        val fake = ops() as FakeOps
        val hub = LiveHub()
        hub.pin("sess_subagent_agent_9")
        val bc = BotCommands(ops = fake, hub = hub, daemonReset = { "noop" })
        val reply = bc.handle("/steer cambiá el rumbo", 9L)!!
        assertEquals("sess_subagent_agent_9" to "cambiá el rumbo", fake.steered.single())
        assertTrue("subagent" in reply.text, reply.text)
        assertTrue("agent_9" in reply.text, "the child must be NAMED: ${reply.text}")
    }

    @Test
    fun steerOnAnOldForkRefusesByTheHostsName() = runBlocking {
        val (bc, _) = commands(ops().apply { steerAnswer = SteerAnswer.Failed("unknown_request", "unknown request type") })
        val reply = bc.handle("/steer probando", 3L)!!
        assertTrue("does not know the «steer» frame" in reply.text, reply.text)
        assertTrue("the updated fork needs a deploy" in reply.text)
    }

    @Test
    fun steerFailureCarriesTheHostsOwnWord() = runBlocking {
        val (bc, _) = commands(ops().apply { steerAnswer = SteerAnswer.Failed("internal", "order to task-77 failed: no target") })
        val reply = bc.handle("/steer probando", 4L)!!
        assertTrue("internal" in reply.text && "no target" in reply.text, reply.text)
    }

    @Test
    fun steerWithTheChannelDownIsDegradedNotSilent() = runBlocking {
        val (bc, _) = commands(ops(status = null))
        val reply = bc.handle("/steer probando", 5L)!!
        assertTrue("down" in reply.text.lowercase(), reply.text)
    }

    @Test
    fun bareSteerSpeaksTheUsage() = runBlocking {
        val (bc, fake) = commands(ops())
        val reply = bc.handle("/steer", 6L)!!
        assertTrue("/steer &lt;text&gt;" in reply.text, reply.text) // ESCAPED — a raw <texto> was the 2/11 poison (400 forever)
        assertEquals(0, fake.steered.size) // nothing fired on a bare command
    }

    @Test
    fun steerWithoutAnActiveConversationIsHonest() = runBlocking {
        val (bc, fake) = commands(ops(status = """{"bot":{"id":"daemon-local","enabled":true},"context":null}"""))
        val reply = bc.handle("/steer probando", 7L)!!
        assertTrue("No active conversation" in reply.text, reply.text)
        assertEquals(0, fake.steered.size)
    }
}
