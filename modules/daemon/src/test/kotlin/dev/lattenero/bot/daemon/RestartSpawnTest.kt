package dev.lattenero.bot.daemon

import dev.lattenero.bot.daemon.nuclear.ProcessEdge
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * /fleet_restart_zcode's daemon edge: the Ghostty tab is armed, awaited and
 * read in that order; a tab that cannot open falls back to the same verb in
 * the daemon; and the fresh pid — never the script's own header — is the
 * only receipt that may claim a restart.
 */
class RestartSpawnTest {

    /** The fake census: `ps` answers whatever the test needs, nothing else runs. */
    private class FakeEdge(var ps: List<Pair<Long, String>> = emptyList()) : ProcessEdge {
        override fun launchctlList(): String = ""

        override fun launchctl(vararg args: String): Int = 0

        override fun psPidComm(): List<Pair<Long, String>> = ps

        override fun kill(pid: Long, signal: String): Boolean = true

        override fun openApp(): Boolean = true

        override fun quitApp(): Boolean = true

        override fun uid(): Long = 501L
    }

    /** The scriptable runner: every call is recorded, every answer is queued. */
    private class FakeRunner(
        private val answers: MutableList<NuScriptRunner.Run>,
        private val onCall: (List<String>) -> Unit = {},
    ) {
        val calls = mutableListOf<List<String>>()

        fun run(
            @Suppress("UNUSED_PARAMETER") script: String,
            argv: List<String>,
            @Suppress("UNUSED_PARAMETER") log: File,
        ): NuScriptRunner.Run {
            calls += argv
            onCall(argv)
            return answers.removeAt(0)
        }
    }

    private fun spawn(edge: FakeEdge, runner: FakeRunner): RestartSpawn = RestartSpawn(
        logFile = Path.of("build/tmp/restart-test.log").toFile(),
        edge = edge,
        run = runner::run,
        clock = { 0L },
    )

    @Test
    fun theTabIsArmedAwaitedReadAndTheFreshPidIsTheReceipt(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        val runner = FakeRunner(
            mutableListOf(
                NuScriptRunner.Run.Ran(exit = 0, tookMs = 10, out = "tab zcode-restart — log /x"),
                NuScriptRunner.Run.Ran(exit = 0, tookMs = 12_000, out = "exited 0 12"),
                NuScriptRunner.Run.Ran(
                    exit = 0,
                    tookMs = 5,
                    out = "✓ killed 41 ZCode\n✓ ZCode is gone; open -a ZCode accepted",
                ),
            ),
        ) { argv ->
            // the tab's run reopens the app: by the await, pid 99 is up
            if ("await" in argv) edge.ps = listOf(41L to "ZCode", 99L to "ZCode")
        }
        val reply = spawn(edge, runner).restart()
        assertEquals(tabArmArgv(), runner.calls[0])
        assertEquals(tabAwaitArgv(), runner.calls[1])
        assertEquals(tabReadArgv(), runner.calls[2])
        assertTrue("Ghostty tab <code>zcode-restart</code>" in reply)
        assertTrue("✓ killed 41 ZCode" in reply)
        assertTrue("ZCode restarted — pid 41 → 99" in reply, "the fresh pid is the receipt")
    }

    @Test
    fun aTabThatCannotOpenFallsBackToTheSameVerbInTheDaemon(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        val runner = FakeRunner(
            mutableListOf(
                NuScriptRunner.Run.Ran(exit = 1, tookMs = 3, out = "⛔ osascript failed: Not authorized"),
                NuScriptRunner.Run.Ran(exit = 0, tookMs = 800, out = "✓ killed 41 ZCode\n✓ ZCode is gone"),
            ),
        ) { argv ->
            // the daemon's own run reopens the app: pid 99 is up afterwards
            if (argv == listOf(VERB)) edge.ps = listOf(41L to "ZCode", 99L to "ZCode")
        }
        val reply = spawn(edge, runner).restart()
        assertEquals(listOf(VERB), runner.calls[1], "the fallback runs the verb itself, not the tab")
        assertTrue("the Ghostty tab did not open" in reply)
        assertTrue("ran <code>restart-zcode</code> from the daemon" in reply)
        assertTrue("ZCode restarted — pid 41 → 99" in reply)
    }

    @Test
    fun aScriptThatDoesNotOpenTheAppNeverClaimsARestart(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        val runner = FakeRunner(
            mutableListOf(
                NuScriptRunner.Run.Ran(exit = 0, tookMs = 10, out = "tab zcode-restart — log /x"),
                NuScriptRunner.Run.Ran(exit = 1, tookMs = 900, out = "exited 1 1"),
                NuScriptRunner.Run.Ran(exit = 0, tookMs = 5, out = "⛔ 1 ZCode process survived two SIGKILL passes"),
            ),
        )
        val reply = spawn(edge, runner).restart()
        assertTrue("exited 1" in reply)
        assertTrue("did not open the app" in reply)
        assertFalse("ZCode restarted" in reply, "a failed script never claims a restart")
    }

    @Test
    fun theReceiptTableNeverInventsARestart() {
        assertTrue("did not open the app" in restartReceipt(opened = false, before = listOf(1L), fresh = null))
        assertTrue("was not running — opened as pid 7" in restartReceipt(true, emptyList(), 7L))
        assertTrue("pid 1 → 7" in restartReceipt(true, listOf(1L), 7L))
        assertTrue("no fresh pid appeared" in restartReceipt(true, listOf(1L), null))
    }

    @Test
    fun theArgvIsTheHubContract() {
        assertEquals(
            listOf("tab", TAB_LABEL, "/Users/lattenero/.local/bin/fleet restart-zcode"),
            tabArmArgv(),
        )
        assertEquals(listOf("tab", "await", TAB_LABEL, "--timeout", "5sec", "--max", "80sec"), tabAwaitArgv())
        assertEquals(listOf("tab", "read", TAB_LABEL, "--tail", "80"), tabReadArgv())
    }
}
