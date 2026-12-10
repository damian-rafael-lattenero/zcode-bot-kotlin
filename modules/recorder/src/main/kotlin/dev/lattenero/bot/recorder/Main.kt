package dev.lattenero.bot.recorder

import kap.Delay
import kap.Kap
import kap.Schedule
import kap.evalGraph
import kap.repeat
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.logging.Logger
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/** The recorder's own log — JUL writes to stderr, the stream launchd captures. */
private val log: Logger = Logger.getLogger("dev.lattenero.bot.recorder")

/**
 * One-shot entry point:
 *
 * `recorder --state-dir DIR --out-dir DIR [--cap-bytes N] [--interval-seconds N]`
 *
 * One pass and exit 0 — the production cadence comes from the LaunchAgent's
 * StartInterval (a fresh JVM per pass is the same self-healing dumb-ring
 * pattern the bot already uses for its outer healer). `--interval-seconds`
 * greater than zero loops instead, for local development only: the pass
 * rides `Kap.repeat(Schedule.spaced(...))` — pass, wait, pass — kap's
 * cadence operator, not the hand-rolled sleep loop it replaces (the CI
 * sweep's classified exemption retired with it, kap-first sweep 2, 3/11).
 * The
 * interval semantics are the old loop's exact: every pass is followed by
 * the wait, and the first failing pass ends the JVM with exit 1 either way.
 */
// The catch is Python's bare except's spirit: the entry degrades with a
// stderr line and a non-zero exit; no exception class is worth
// distinguishing here (launchd logs it).
@Suppress("TooGenericExceptionCaught")
fun main(args: Array<String>) {
    val cfg = parseArgs(args)
    log.info("recorder: out=${cfg.outDir} cap=${cfg.capBytes} interval=${cfg.intervalSeconds}s")

    val recorder = Recorder(cfg.stateDir, cfg.outDir, cfg.capBytes)
    runBlocking {
        val pass = Kap {
            val lines = recorder.runPass()
            println("recorded $lines lines -> ${cfg.outDir}")
        }
        val loop =
            if (cfg.intervalSeconds > 0) pass.repeat(Schedule.spaced(Delay(cfg.intervalSeconds.seconds))) else pass
        loop.evalGraph()
        // a failed pass propagates out of the loop: stderr + exit 1, launchd's log
    }
}

/** The launch flags, parsed — one value, no vars: the flag walk is [parseArgs]'s own fold. */
private data class RecorderArgs(
    val stateDir: File,
    val outDir: File,
    val capBytes: Long,
    val intervalSeconds: Long,
)

/** `--flag value` pairs, walked tail-recursively — an unknown flag refuses to start (exit 2). */
private fun parseArgs(args: Array<String>): RecorderArgs {
    val defaults = RecorderArgs(
        stateDir = File(System.getProperty("user.home"), ".zcode/hooks/state"),
        outDir = File(System.getProperty("user.home"), ".zcode/bot-recordings"),
        capBytes = Recorder.DEFAULT_CAP_BYTES,
        intervalSeconds = 0L,
    )
    tailrec fun walk(i: Int, acc: RecorderArgs): RecorderArgs = when {
        i >= args.size -> acc
        else -> when (args[i]) {
            "--state-dir" -> walk(i + 2, acc.copy(stateDir = File(args.getValue(i + 1, "--state-dir"))))
            "--out-dir" -> walk(i + 2, acc.copy(outDir = File(args.getValue(i + 1, "--out-dir"))))
            "--cap-bytes" -> walk(i + 2, acc.copy(capBytes = args.getValue(i + 1, "--cap-bytes").toLong()))
            "--interval-seconds" ->
                walk(i + 2, acc.copy(intervalSeconds = args.getValue(i + 1, "--interval-seconds").toLong()))

            else -> {
                System.err.println("unknown flag: ${args[i]}")
                exitProcess(2)
            }
        }
    }
    return walk(0, defaults)
}

private fun Array<String>.getValue(index: Int, flag: String): String =
    getOrNull(index) ?: run {
        System.err.println("$flag needs a value")
        kotlin.system.exitProcess(2)
    }
