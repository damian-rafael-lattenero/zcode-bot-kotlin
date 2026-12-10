package dev.lattenero.bot.daemon.nuclear

import dev.lattenero.bot.channel.RestartMode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * /restart, the app alone: the polite half reports SURVIVAL honestly (this
 * app's quit only closes the window), the forced half walks the measured
 * bootout→watch→kill→reopen rungs, and a fresh pid is the only receipt
 * that counts as "restarted".
 */
class AppRestartLadderTest {

    /** The fake edge: a scriptable Mac whose bootout and KILL really land. */
    private class FakeEdge(
        var listOutput: String = "",
        var ps: List<Pair<Long, String>> = emptyList(),
    ) : ProcessEdge {
        val launchctlCalls = mutableListOf<String>()
        val kills = mutableListOf<Pair<Long, String>>()
        var quitCalls = 0
        var quitAnswer = true
        var quitLands = false
        var bootoutKillsApp = true
        var openCalls = 0
        var openPid: Long? = null
        private val uid = 501L

        override fun launchctlList(): String = listOutput

        override fun launchctl(vararg args: String): Int {
            launchctlCalls += args.joinToString(" ")
            if (args.firstOrNull() == "bootout") {
                val label = args.last()
                listOutput = listOutput.lineSequence().filterNot { it.endsWith(label) }.joinToString("\n")
                if (bootoutKillsApp) ps = ps.filterNot { it.second == "ZCode" }
            }
            return 0
        }

        override fun psPidComm(): List<Pair<Long, String>> = ps

        /** A stubborn main dies only at KILL — the measured reason the ladder escalates. */
        override fun kill(pid: Long, signal: String): Boolean {
            kills += pid to signal
            if (signal == "KILL") ps = ps.filterNot { it.first == pid }
            return true
        }

        override fun openApp(): Boolean {
            openCalls += 1
            openPid?.let { ps = ps + (it to "ZCode") }
            return true
        }

        override fun quitApp(): Boolean {
            quitCalls += 1
            if (quitLands) ps = ps.filterNot { it.second == "ZCode" }
            return quitAnswer
        }

        override fun uid(): Long = uid
    }

    private fun ladder(edge: FakeEdge) = AppRestartLadder(edge = edge, clock = { 0L })

    @Test
    fun theFreshPidIsTheOneThatWasNotThereBefore() {
        assertEquals(2L, freshAppPidOf(listOf(1L), listOf(1L to "ZCode", 2L to "ZCode")))
        assertEquals(null, freshAppPidOf(listOf(1L, 2L), listOf(1L to "ZCode", 2L to "ZCode")))
        assertEquals(3L, freshAppPidOf(emptyList(), listOf(3L to "ZCode")))
    }

    @Test
    fun bareWithTheAppDownJustOpensIt(): Unit = runTest {
        val edge = FakeEdge()
        edge.openPid = 7L
        val report = ladder(edge).run(RestartMode.Graceful)
        assertEquals(0, edge.quitCalls, "nothing to quit — no osascript ask")
        assertEquals(1, edge.openCalls)
        assertEquals(RestartOutcome.Reopened(emptyList(), 7L), report.outcome)
        assertTrue("was not running" in report.summary())
    }

    @Test
    fun aQuitThatLandsReopensAsANewPid(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        edge.quitLands = true
        edge.openPid = 77L
        val report = ladder(edge).run(RestartMode.Graceful)
        assertEquals(1, edge.quitCalls)
        assertEquals(RestartOutcome.Reopened(listOf(41L), 77L), report.outcome)
        assertTrue("pid 41 → 77" in report.summary())
        assertTrue("polite quit" in report.summary())
        assertTrue(report.steps.first { it.step == "quit landed" }.ok)
    }

    @Test
    fun aQuitThatOnlyClosesTheWindowIsAnHonestSurvival(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        edge.quitLands = false
        val report = ladder(edge).run(RestartMode.Graceful)
        assertEquals(1, edge.quitCalls)
        assertEquals(RestartOutcome.StillRunning(listOf(41L)), report.outcome)
        assertEquals(0, edge.openCalls, "a surviving app is never reopened behind its back")
        assertTrue("still running" in report.summary())
        assertTrue("/restart --force" in report.summary(), "the honest next door")
        assertFalse(report.steps.first { it.step == "quit landed" }.ok)
    }

    @Test
    fun aRefusedQuitIsSaidWithoutWaitingForADeadline(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        edge.quitAnswer = false
        val report = ladder(edge).run(RestartMode.Graceful)
        assertEquals(RestartOutcome.StillRunning(listOf(41L)), report.outcome)
        assertTrue("still running" in report.summary())
    }

    @Test
    fun forceBootsOutTheLabelWatchesTheComebackAndReopens(): Unit = runTest {
        val edge = FakeEdge(
            listOutput = "76826\t0\tapplication.dev.zcode.app.1.2.3",
            ps = listOf(41L to "ZCode", 32968L to "/Applications/ZCode.app/Contents/Frameworks/ZCode Helper"),
        )
        edge.openPid = 99L
        val report = ladder(edge).run(RestartMode.Force)
        assertTrue(edge.launchctlCalls.contains("bootout gui/501/application.dev.zcode.app.1.2.3"))
        assertEquals(emptyList(), edge.kills, "bootout killed the tree — no survivor to escalate")
        assertEquals(RestartOutcome.Reopened(listOf(41L), 99L), report.outcome)
        assertTrue("bootout + reopen" in report.summary())
        assertTrue("pid 41 → 99" in report.summary())
    }

    @Test
    fun forceKillsAnUnregisteredMainWhenNoLabelExists(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        edge.openPid = 55L
        val report = ladder(edge).run(RestartMode.Force)
        assertEquals(listOf(41L to "KILL"), edge.kills, "no label: the main is killed directly")
        assertEquals(RestartOutcome.Reopened(listOf(41L), 55L), report.outcome)
        assertTrue(report.steps.first { it.step == "bootout" }.detail.contains("no label"))
    }

    @Test
    fun forceEscalatesTermThenKillForASurvivor(): Unit = runTest {
        val edge = FakeEdge(
            listOutput = "76826\t0\tapplication.dev.zcode.app.1.2.3",
            ps = listOf(41L to "ZCode"),
        )
        edge.bootoutKillsApp = false // the stubborn case: the label went, the main stayed
        edge.openPid = 55L
        val report = ladder(edge).run(RestartMode.Force)
        assertEquals(listOf(41L to "TERM", 41L to "KILL"), edge.kills)
        assertEquals(RestartOutcome.Reopened(listOf(41L), 55L), report.outcome)
    }

    @Test
    fun noFreshPidIsNeverAFakeRestart(): Unit = runTest {
        val edge = FakeEdge(ps = listOf(41L to "ZCode"))
        edge.quitLands = true
        edge.openPid = null
        val report = ladder(edge).run(RestartMode.Graceful)
        assertEquals(RestartOutcome.Reopened(listOf(41L), null), report.outcome)
        assertTrue("did not answer a fresh pid" in report.summary())
        assertTrue("check the screen" in report.summary())
    }
}
