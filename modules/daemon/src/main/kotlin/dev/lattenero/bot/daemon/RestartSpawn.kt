package dev.lattenero.bot.daemon

import dev.lattenero.bot.contracts.PyText
import dev.lattenero.bot.daemon.nuclear.MacProcessEdge
import dev.lattenero.bot.daemon.nuclear.ProcessEdge
import dev.lattenero.bot.daemon.nuclear.appPidsOf
import dev.lattenero.bot.daemon.nuclear.freshAppPidOf
import io.github.oshai.kotlinlogging.KotlinLogging
import kap.Convergence
import kap.converge
import kotlinx.coroutines.delay
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * /fleet_restart_zcode's daemon edge — the app alone, the HARD way, OUTSIDE
 * ZCode (the owner's 10/12).
 *
 * The old /restart used the quit EVENT: with a prompt running the app
 * answered with the «Quit Z Code? In-progress sessions» modal, the polite
 * osascript never landed, and the phone saw no restart. The owner's fix:
 * the hard restart runs in a Ghostty tab (`fleet tab`) — a process outside
 * ZCode's tree, where no dialog and no dying host can touch it — and that
 * tab runs the fleet verb [VERB] (SIGKILL every ZCode process, then
 * reopen). This class arms the tab, waits on the runner's own `run.status`
 * (the completion event; the budget is the deadline), reads the tab's
 * words, and verifies the FRESH pid as the only receipt that counts.
 *
 * A tab that cannot open (no Ghostty, TCC refusing the Apple Event) is said
 * — and the SAME verb runs from the daemon instead: the daemon is a
 * launchd sibling of the app, still outside ZCode, so the restart lands
 * either way and the reply names the vehicle honestly.
 *
 * [logFile] is the runner's last-run capture (the caller owns the logs dir).
 */
internal class RestartSpawn(
    private val logFile: File,
    private val fleetScript: String = FleetCommands.SCRIPT,
    private val edge: ProcessEdge = MacProcessEdge(),
    private val run: (String, List<String>, File) -> NuScriptRunner.Run = NuScriptRunner::run,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** Arm the tab, wait for its status, read its words, verify the fresh pid. */
    suspend fun restart(): String {
        val before = appPidsOf(edge.psPidComm())
        logger.info { "restart: arming Ghostty tab $TAB_LABEL (before=$before, log=${logFile.absolutePath})" }
        val launch = run(fleetScript, tabArmArgv(), logFile)
        val launchOut = (launch as? NuScriptRunner.Run.Ran)?.out.orEmpty()
        val armed = launch is NuScriptRunner.Run.Ran && launch.exit == 0
        if (!armed) {
            logger.warn { "restart: the Ghostty tab did not arm — running $VERB from the daemon: ${launchOut.trim()}" }
            return fallback(launchOut, before)
        }
        val awaited = run(fleetScript, tabAwaitArgv(), logFile)
        val words = (run(fleetScript, tabReadArgv(), logFile) as? NuScriptRunner.Run.Ran)?.out.orEmpty()
        val opened = awaited is NuScriptRunner.Run.Ran && awaited.exit == 0
        val fresh = if (opened) awaitFreshPid(before) else null
        logger.info { "restart: tab $TAB_LABEL — opened=$opened, fresh=$fresh, before=$before" }
        return tabReply(awaited, words, restartReceipt(opened, before, fresh))
    }

    /** The honest fallback: the same verb, from the daemon — still outside ZCode. */
    private suspend fun fallback(tabOut: String, before: List<Long>): String {
        val direct = run(fleetScript, listOf(VERB), logFile)
        val opened = direct is NuScriptRunner.Run.Ran && direct.exit == 0
        val fresh = if (opened) awaitFreshPid(before) else null
        logger.info { "restart: daemon fallback — opened=$opened, fresh=$fresh, before=$before" }
        return fallbackReply(tabOut, direct, restartReceipt(opened, before, fresh))
    }

    /**
     * Bounded, event-bound: a pid NOT in [before] is the event; the deadline
     * and the poll cap end the wait honestly. Never runs when the script
     * itself failed (a resurrection would read as a restart).
     */
    private suspend fun awaitFreshPid(before: List<Long>): Long? {
        val deadline = clock() + OPEN_TIMEOUT.inWholeMilliseconds
        // converge is the lawful bounded poll: the fresh pid, the deadline and
        // the poll cap are the three verdicts of one state machine.
        return converge<Pair<Int, Long?>>(0 to null) { (probes, _) ->
            val fresh = freshAppPidOf(before, edge.psPidComm())
            when {
                fresh != null -> Convergence.Stop(probes to fresh)
                clock() >= deadline -> Convergence.Stop(probes to null)
                probes + 1 >= OPEN_POLLS -> Convergence.Stop(probes to null)
                else -> {
                    delay(OPEN_EVERY)
                    Convergence.Next((probes + 1) to null)
                }
            }
        }.second
    }
}

/** The fleet verb the tab runs — one name in the hub, the phone and the deploy. */
internal const val VERB = "restart-zcode"

/** The tab's title (the run's own directory: ~/.fleet/tabs/<label>). */
internal const val TAB_LABEL = "zcode-restart"

/**
 * The tab's command: the hub's ABSOLUTE door, never the bare alias — the tab
 * inherits the daemon's PATH (no ~/.local/bin) and a bare `fleet` would not
 * resolve.
 */
private const val FLEET_DOOR = "/Users/lattenero/.local/bin/fleet"

/** The first await budget and the cap: the doubling ladder ends well inside the runner's 90 s. */
private const val AWAIT_FIRST = "5sec"
private const val AWAIT_CAP = "80sec"

/** The tab words' tail: the verdict and the receipts live at the end. */
private const val TAIL = "80"

/** The fresh-pid wait: the reopen's own bound (LaunchServices + a cold Electron start). */
internal val OPEN_TIMEOUT: Duration = 30.seconds
internal const val OPEN_POLLS = 30
internal val OPEN_EVERY = 1.seconds

/** Pure: the tab launcher's argv. */
internal fun tabArmArgv(): List<String> = listOf("tab", TAB_LABEL, "$FLEET_DOOR $VERB")

/** Pure: the status wait — the event is the runner's run.status, never a guessed sleep. */
internal fun tabAwaitArgv(): List<String> =
    listOf("tab", "await", TAB_LABEL, "--timeout", AWAIT_FIRST, "--max", AWAIT_CAP)

/** Pure: the words' read (control codes stripped by the hub). */
internal fun tabReadArgv(): List<String> = listOf("tab", "read", TAB_LABEL, "--tail", TAIL)

/**
 * Pure: the receipt — the ONLY line allowed to claim a restart. A failed
 * script never claims one: its own words are the whole truth.
 */
internal fun restartReceipt(opened: Boolean, before: List<Long>, fresh: Long?): String = when {
    !opened -> "✋ $VERB did not open the app — the words above are the whole truth."
    fresh != null && before.isEmpty() -> "🔄 ZCode was not running — opened as pid $fresh."
    fresh != null -> "🔄 ZCode restarted — pid ${before.joinToString()} → $fresh."
    before.isEmpty() -> "⚠️ no ZCode pid appeared in ${OPEN_TIMEOUT.inWholeSeconds} s — check the screen."
    else -> "⚠️ the old pids ${before.joinToString()} are gone, but no fresh pid appeared in " +
        "${OPEN_TIMEOUT.inWholeSeconds} s — check the screen."
}

/** The tab's report: the verdict from run.status, the script's words, the receipt. */
internal fun tabReply(awaited: NuScriptRunner.Run, words: String, receipt: String): String =
    "🔥 <b>hard restart</b> — Ghostty tab <code>$TAB_LABEL</code>, ${verdictOf(awaited)}" +
        block(words) + "\n" + receipt

/** The daemon-fallback report: WHY the tab did not open, the verb's words, the receipt. */
internal fun fallbackReply(tabOut: String, direct: NuScriptRunner.Run, receipt: String): String {
    val why = tabOut.trim().lineSequence().lastOrNull { it.isNotBlank() } ?: "no words"
    return "⚠️ the Ghostty tab did not open (<code>${PyText.esc(why.take(WHY_CAP))}</code>) — " +
        "ran <code>$VERB</code> from the daemon, ${verdictOf(direct)}:" +
        block((direct as? NuScriptRunner.Run.Ran)?.out.orEmpty()) + "\n" + receipt
}

/** One run's verdict word (the script's exit code is the truth, never its header). */
private fun verdictOf(run: NuScriptRunner.Run): String = when (run) {
    is NuScriptRunner.Run.Ran -> if (run.exit == 0) "done in ${run.tookMs / MS_PER_SECOND}s" else "exited ${run.exit}"
    NuScriptRunner.Run.TimedOut -> "did not finish within $AWAIT_CAP"
    is NuScriptRunner.Run.Errored -> "could not spawn: ${run.reason}"
}

/** The script's words in one `<pre>`; empty output adds nothing. */
private fun block(words: String): String {
    val body = words.trim()
    return if (body.isEmpty()) "" else "\n<pre>${PyText.esc(body)}</pre>"
}

/** The launcher's failure words keep the reply readable (the whole line lives in the log). */
private const val WHY_CAP = 200

/** The runner's tookMs is milliseconds. */
private const val MS_PER_SECOND = 1_000
