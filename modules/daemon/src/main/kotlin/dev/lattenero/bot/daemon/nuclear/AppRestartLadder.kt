package dev.lattenero.bot.daemon.nuclear

import dev.lattenero.bot.channel.RestartMode
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * /restart — THE APP ALONE (the owner's 10/12: a bot command that restarts
 * ZCode on the Mac, with `--force`).
 *
 * It walks the same macOS truths the nuclear ladder measured, and nothing
 * else: `osascript` quit usually only closes this app's window, launchd
 * bootout is the ONLY death without resurrection (SIGKILL alone comes back
 * ~8 s later, measured 13/10), and `open -a ZCode` is the fresh start.
 * What it NEVER touches: the zcode CLIs, the daemon itself, the bot —
 * those belong to /nuclear.
 *
 * The decisions are pure ([appLabelsOf], [appPidsOf], [freshAppPidOf]);
 * the effects live behind [ProcessEdge].
 */
class AppRestartLadder(
    private val edge: ProcessEdge,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /** The whole run — every step logged, the report's outcome is what the census VERIFIED. */
    suspend fun run(mode: RestartMode): AppRestartReport {
        logger.info { "restart: mode=$mode — app pids before: ${appPidsOf(edge.psPidComm())}" }
        val report = when (mode) {
            RestartMode.Graceful -> graceful()
            RestartMode.Force -> force()
        }
        logger.info { "restart: ${report.summary()}" }
        return report
    }

    /**
     * The polite half: ask, wait for the app to answer the death, reopen.
     * An app that survives is an HONEST outcome — this app's quit only
     * closes its window (the fork deploy's measurement), and faking a
     * restart would be the lie.
     */
    @Suppress("ReturnCount") // one verdict per shape: nothing to quit, the quit refused/survived, the reopen
    private suspend fun graceful(): AppRestartReport {
        val before = appPidsOf(edge.psPidComm())
        val steps = mutableListOf<StepOutcome>()
        if (before.isEmpty()) {
            steps += StepOutcome("quit", true, "not running — nothing to ask")
            return reopen(RestartMode.Graceful, before, steps)
        }
        val sent = edge.quitApp()
        logger.info { "restart step osascript quit -> $sent" }
        steps += StepOutcome("quit", sent, if (sent) "osascript quit sent" else "osascript refused")
        if (!sent || !awaitGone()) {
            val pids = appPidsOf(edge.psPidComm())
            steps += StepOutcome("quit landed", false, "still running (${pids.joinToString()})")
            return AppRestartReport(RestartMode.Graceful, steps, RestartOutcome.StillRunning(pids))
        }
        steps += StepOutcome("quit landed", true, "the app is down")
        return reopen(RestartMode.Graceful, before, steps)
    }

    /**
     * The hard half: bootout the launchd label (the death that sticks),
     * the anti-resurrection watch, TERM→KILL for anything left, reopen.
     */
    private suspend fun force(): AppRestartReport {
        val before = appPidsOf(edge.psPidComm())
        val steps = mutableListOf<StepOutcome>()
        val uid = edge.uid()
        val labels = appLabelsOf(edge.launchctlList())
        val bootCodes = labels.map { label ->
            val code = edge.launchctl("bootout", "gui/$uid/$label")
            logger.info { "restart step bootout gui/$uid/$label -> exit $code" }
            code
        }
        val booted = bootCodes.any { it == 0 }
        if (labels.isEmpty()) {
            // no launchd label: the app may still run unregistered — kill the main directly
            before.forEach { edge.kill(it, SIGKILL) }
            steps += StepOutcome("bootout", before.isNotEmpty(), "no label — SIGKILL ${before.size} main pid(s)")
        } else {
            steps += StepOutcome("bootout", booted, labels.joinToString())
        }
        // the anti-resurrection watch: launchd loves a comeback
        delay(RESURRECTION_WATCH)
        val revived = appLabelsOf(edge.launchctlList())
        if (revived.isNotEmpty()) {
            logger.warn { "restart: the app resurrected ($revived) — bootout again" }
            revived.forEach { edge.launchctl("bootout", "gui/$uid/$it") }
            delay(RESURRECTION_WATCH)
        }
        killSurvivors(steps)
        return reopen(RestartMode.Force, before, steps)
    }

    /** One two-rung kill for a main that outlived its label: TERM → grace → census → KILL → grace → census. */
    private suspend fun killSurvivors(steps: MutableList<StepOutcome>) {
        val alive = appPidsOf(edge.psPidComm())
        if (alive.isEmpty()) {
            steps += StepOutcome("kill survivors", true, "none")
            return
        }
        alive.forEach { edge.kill(it, SIGTERM) }
        delay(TERM_GRACE)
        val stubborn = appPidsOf(edge.psPidComm())
        if (stubborn.isNotEmpty()) {
            stubborn.forEach { edge.kill(it, SIGKILL) }
            delay(KILL_GRACE)
        }
        val left = appPidsOf(edge.psPidComm())
        steps += StepOutcome(
            "kill survivors",
            left.isEmpty(),
            if (left.isEmpty()) "${alive.size} down" else "${left.size} survived",
        )
    }

    /** The reopen + the fresh-pid receipt: `open` alone is a request, a NEW pid is the app. */
    private suspend fun reopen(
        mode: RestartMode,
        before: List<Long>,
        steps: MutableList<StepOutcome>,
    ): AppRestartReport {
        val opened = edge.openApp()
        logger.info { "restart step open -a ZCode -> $opened" }
        steps += StepOutcome("reopen", opened, "open -a ZCode")
        val fresh = awaitFreshPid(before)
        steps += StepOutcome(
            "fresh pid",
            fresh != null,
            fresh?.toString() ?: "none in ${OPEN_TIMEOUT.inWholeSeconds} s",
        )
        return AppRestartReport(mode, steps, RestartOutcome.Reopened(before, fresh))
    }

    /** Bounded, event-bound: no ZCode main left is the event; the clock and the poll count are the deadlines. */
    @Suppress("ReturnCount") // one verdict per early exit: gone, clock ran out, polls ran out
    private suspend fun awaitGone(): Boolean {
        val deadline = clock() + QUIT_TIMEOUT.inWholeMilliseconds
        for (poll in 1..QUIT_POLLS) {
            if (appPidsOf(edge.psPidComm()).isEmpty()) return true
            if (clock() >= deadline) return false
            delay(QUIT_EVERY)
        }
        return false
    }

    /** Bounded: a pid NOT in [before] is the event; the deadline and the poll count end the wait honestly. */
    @Suppress("ReturnCount") // one verdict per early exit: fresh pid, clock ran out, polls ran out
    private suspend fun awaitFreshPid(before: List<Long>): Long? {
        val deadline = clock() + OPEN_TIMEOUT.inWholeMilliseconds
        for (poll in 1..OPEN_POLLS) {
            freshAppPidOf(before, edge.psPidComm())?.let { return it }
            if (clock() >= deadline) return null
            delay(OPEN_EVERY)
        }
        return null
    }

    companion object {
        /** The polite quit's bound: osascript's ask plus the app's own shutdown. */
        val QUIT_TIMEOUT: Duration = 20.seconds
        const val QUIT_POLLS = 20
        val QUIT_EVERY = 1.seconds

        /** The reopen's bound: LaunchServices plus a cold Electron start. */
        val OPEN_TIMEOUT: Duration = 30.seconds
        const val OPEN_POLLS = 30
        val OPEN_EVERY = 1.seconds

        // the nuclear ladder's MEASURED rungs, reused: one clock for the same macOS tricks
        val RESURRECTION_WATCH = NuclearLadder.RESURRECTION_WATCH
        val TERM_GRACE = NuclearLadder.TERM_GRACE
        val KILL_GRACE = NuclearLadder.KILL_GRACE

        private const val SIGTERM = "TERM"
        private const val SIGKILL = "KILL"
    }
}

/** Pure: the app pid that was NOT there before the reopen — the fresh process is the receipt. */
fun freshAppPidOf(before: List<Long>, ps: List<Pair<Long, String>>): Long? =
    appPidsOf(ps).firstOrNull { it !in before }

/** What the census verified at the end — the ladder's only three truths. */
sealed interface RestartOutcome {
    /** The app went down (or was never up) and `open` ran; [newPid] is the fresh process, null when none showed. */
    data class Reopened(val oldPids: List<Long>, val newPid: Long?) : RestartOutcome

    /** The polite quit did not land: the app never died and nothing was reopened. */
    data class StillRunning(val pids: List<Long>) : RestartOutcome
}

/** The whole /restart run's evidence — the phone reads [summary], the log keeps every step. */
data class AppRestartReport(
    val mode: RestartMode,
    val steps: List<StepOutcome>,
    val outcome: RestartOutcome,
) {
    /** The phone's answer: the verdict first, the steps only when something failed. */
    fun summary(): String = when (val verdict = outcome) {
        is RestartOutcome.StillRunning ->
            "✋ ZCode is still running (pid ${verdict.pids.joinToString()}) — the polite quit only closes " +
                "its window. Repeat with /restart --force to kill and reopen."

        is RestartOutcome.Reopened -> when {
            verdict.newPid == null ->
                "⚠️ ZCode did not answer a fresh pid in ${AppRestartLadder.OPEN_TIMEOUT.inWholeSeconds} s — " +
                    "check the screen.\n" + steps.joinToString("\n") { it.line() }

            verdict.oldPids.isEmpty() ->
                "🔄 ZCode was not running — opened as pid ${verdict.newPid}. " +
                    "The bot's channel reconnects on its own."

            else ->
                "🔄 ZCode restarted (${mode.note()}) — pid ${verdict.oldPids.joinToString()} → " +
                    "${verdict.newPid}. The bot's channel reconnects on its own."
        }
    }

    private fun RestartMode.note(): String = when (this) {
        RestartMode.Graceful -> "polite quit"
        RestartMode.Force -> "bootout + reopen"
    }
}
