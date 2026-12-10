package dev.lattenero.bot.channel

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * /restart — the owner's command (10/12): bare asks the polite half,
 * `--force` the hard one, a stray word touches nothing, and an unwired
 * daemon says so instead of pretending. The palette and the destructive
 * gate know it too.
 */
class RestartCommandTest {

    private class FakeOps : ChannelOps {
        override suspend fun query(query: ChannelQuery) = QueryAnswer.Failed("internal", "not needed here")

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

        override suspend fun enqueueInbound(text: String, messageId: String, receivedAt: Long) = 0

        override suspend fun subscribe(taskId: String, workspacePath: String) {}
    }

    private val asked = mutableListOf<RestartMode>()

    private fun commands(): BotCommands = BotCommands(
        ops = FakeOps(),
        hub = LiveHub(),
        daemonReset = { "ladder ok" },
        appRestart = { mode ->
            asked += mode
            "🔄 fake report for $mode"
        },
        clock = { 1_000_000L },
    )

    @Test
    fun bareAsksThePoliteHalf() = runBlocking<Unit> {
        val reply = assertNotNull(commands().handle("/restart", 1L), "handle answers every command")
        assertEquals(listOf(RestartMode.Graceful), asked)
        assertEquals("🔄 fake report for Graceful", reply.text)
    }

    @Test
    fun forceAsksTheHardHalf() = runBlocking<Unit> {
        commands().handle("/restart --force", 2L)
        assertEquals(listOf(RestartMode.Force), asked)
    }

    @Test
    fun aStrayWordAnswersUsageAndTouchesNothing() = runBlocking<Unit> {
        val reply = assertNotNull(commands().handle("/restart suave", 3L), "handle answers every command")
        assertTrue("is not a restart mode" in reply.text)
        assertEquals(emptyList(), asked, "an unknown argument never guesses")
    }

    @Test
    fun anUnwiredDaemonSaysSoAndTouchesNothing() = runBlocking<Unit> {
        val cmds = BotCommands(
            ops = FakeOps(),
            hub = LiveHub(),
            daemonReset = { "ladder ok" },
            clock = { 1_000_000L },
        )
        val reply = assertNotNull(cmds.handle("/restart --force", 4L), "handle answers every command")
        assertTrue("not wired" in reply.text)
        assertEquals(emptyList(), asked)
    }

    @Test
    fun thePaletteAndTheGateKnowIt() {
        assertTrue(BotCommands.MENU.any { it.name == "restart" })
        assertTrue("/restart" in BotCommands.HELP)
        assertTrue(isDestructiveTap("/restart --force"), "the callback fallback's spelling is destructive")
    }

    @Test
    fun theParserIsTheModeTable() {
        assertEquals(RestartMode.Graceful, restartModeOf(""))
        assertEquals(RestartMode.Graceful, restartModeOf("   "))
        assertEquals(RestartMode.Force, restartModeOf("--force"))
        assertEquals(RestartMode.Force, restartModeOf(" FORCE "))
        assertNull(restartModeOf("soft"))
        assertNull(restartModeOf("/restart"))
    }
}
