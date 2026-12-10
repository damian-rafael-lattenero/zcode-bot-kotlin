package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.BotCommands
import dev.lattenero.bot.channel.PaletteOrder
import dev.lattenero.bot.channel.SpineShadow
import dev.lattenero.bot.daemon.bus.EventBusKnob
import dev.lattenero.bot.daemon.metrics.Lane
import dev.lattenero.bot.daemon.metrics.MetricsKnob
import dev.lattenero.bot.daemon.metrics.MetricsStack
import dev.lattenero.bot.daemon.otel.OtelKnob
import dev.lattenero.bot.daemon.otel.OtelStack
import dev.lattenero.bot.daemon.send.DaemonSend
import dev.lattenero.bot.daemon.send.LiveLane
import dev.lattenero.bot.daemon.send.SendKnob
import dev.lattenero.bot.daemon.send.SendLanes
import dev.lattenero.bot.daemon.send.buildLanes
import dev.lattenero.bot.daemon.send.SendLeg
import dev.lattenero.bot.daemon.send.SendLegs
import dev.lattenero.bot.daemon.notifications.NotificationsKnob
import dev.lattenero.bot.daemon.send.SendMode
import dev.lattenero.bot.daemon.shadow.ShadowLog
import dev.lattenero.bot.daemon.spectator.SpectatorOrchestrator
import dev.lattenero.bot.daemon.zconn.WATCHER
import dev.lattenero.bot.daemon.zconn.ZconnShadow
import io.github.oshai.kotlinlogging.KotlinLogging
import kap.Delay
import kap.HeartbeatInterval
import kap.Kap
import kap.ProcessExhaustedException
import kap.ProcessName
import kap.ProcessStoppedException
import kap.RestartDelay
import kap.RestartPolicy
import kap.Schedule
import kap.blocking
import kap.evalGraph
import kap.fs.Heartbeat
import kap.process
import kap.repeat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The B1 shadow daemon: one long-lived JVM, one KAP `Process` per watcher.
 * B1a: zconn. B1b: the spectator — an orchestrator Process scans the turn
 * markers every 2 s (what the on_user_prompt hook does for Python) and
 * starts one per-turn `Process` per markerless-worker session; each turn's
 * body completes when the marker dies, so the handle list drains itself.
 * Cadence is schedule algebra, bugs restart under the convergence law, the
 * heartbeat beats at its own pace, and launchd's KeepAlive is the dumb
 * outer ring.
 *
 * Shadow mode: it never sends. Decisions land in the shadow dir under
 * `<home>/shadow` for the parity diff; the Python bot keeps speaking
 * (ADR-023/024). B2's cutover knob (`<home>/daemon.json`, read at boot)
 * adds DRY-RUN (compose the exact request and log it, redacted, without
 * posting) and LIVE (the daemon owns the Telegram send through the
 * transport, sharing Python's cooldown/outbox/tg-last-ph; Python keeps
 * polling getUpdates — this daemon NEVER polls, ADR-001's single
 * reader). Rollback is the knob back to shadow.
 */
// The composition root: wiring only, no logic to extract.
@Suppress("LongMethod", "CyclomaticComplexMethod") // wiring breadth, not logic depth
fun main(args: Array<String>) {
    val cfg = DaemonConfig.parse(args.toList())
    val logger = KotlinLogging.logger("daemon")
    logger.info { "daemon starting: home=${cfg.homeDir} base=${cfg.baseDir} interval=${cfg.interval}" }
    runBlocking { transportSelftest(cfg.baseDir, logger) }

    // B2's cutover knob: read ONCE at boot (a mode change is a restart).
    val knobFile = File(cfg.homeDir, SendKnob.FILE_NAME)
    val knob = SendKnob.load(knobFile)
    if (knob.warning != null) logger.warn { "send knob $knobFile: ${knob.warning}" }
    logger.info { "send knob: mode=${knob.mode} (file=$knobFile)" }

    // B3b's poll knob: SHIPPED OFF — Python owns getUpdates until the
    // retirement (ADR-001's single reader; retire-python.nu flips this).
    val pollKnob = PollKnob.load(knobFile)
    if (pollKnob.warning != null) logger.warn { "poll knob $knobFile: ${pollKnob.warning}" }
    logger.info {
        val who = if (pollKnob.on) "this daemon OWNS getUpdates" else "Python keeps the phone's reads"
        "poll knob: on=${pollKnob.on} ($who)"
    }

    // U1b's bus knob (ADR-019): read ONCE at boot, SHIPPED OFF. With the
    // knob off the producer is never built — the tap points are no-ops and
    // the daemon does exactly what it did before U1b.
    val busKnob = EventBusKnob.load(knobFile)
    if (busKnob.warning != null) logger.warn { "event_bus knob $knobFile: ${busKnob.warning}" }
    logger.info { "event_bus knob: on=${busKnob.on} (file=$knobFile)" }

    // memory_inject (ADR-020) RETIRED: the CLI's UserPromptSubmit hook carries
    // the memory into every session as model-only context — always present,
    // never in the prompt text. The daemon.json key (if present) stays inert.

    // E2's metrics knob: read ONCE at boot, SHIPPED OFF. OFF is the strict
    // zero — the no-op facade, no registry, no listener; the daemon is
    // byte-for-byte the pre-E2 one. ON builds the Micrometer registry and
    // (below) the 127.0.0.1-only /metrics listener.
    val metricsKnob = MetricsKnob.load(knobFile)
    if (metricsKnob.warning != null) logger.warn { "metrics knob $knobFile: ${metricsKnob.warning}" }
    logger.info { "metrics knob: on=${metricsKnob.on} port=${metricsKnob.port} (file=$knobFile)" }
    val metricsStack = MetricsStack.fromKnob(metricsKnob)
    val metrics = metricsStack.metrics
    val metricsServer = metricsStack.startEndpoint()
    if (metricsServer != null) {
        logger.info { "metrics endpoint ON: http://127.0.0.1:${metricsKnob.port}/metrics (loopback only)" }
    }

    // E3's otel knob: read ONCE at boot, SHIPPED OFF. OFF is the strict
    // zero — no SDK, no exporter, no batch thread, no tracker; the daemon
    // is byte-for-byte the pre-E3 one. ON builds the SDK and the batch
    // OTLP exporter: it EXPORTS to the endpoint (the batch's own thread —
    // a dead collector is one log line, never a broken turn) and binds
    // nothing.
    val otelKnob = OtelKnob.load(knobFile)
    if (otelKnob.warning != null) logger.warn { "otel knob $knobFile: ${otelKnob.warning}" }
    logger.info { "otel knob: on=${otelKnob.on} endpoint=${otelKnob.endpoint} (file=$knobFile)" }
    val otelStack = OtelStack.fromKnob(otelKnob, log = { message -> logger.warn { message } })
    if (otelStack.tracker != null) {
        logger.info { "otel ON: batch OTLP → ${otelKnob.endpoint} (exports only, binds nothing)" }
    }
    // The owner's key-moment notifications (🔔): read ONCE at boot. The
    // house knobs' INVERSE: garbage stays ON (the owner's explicit order
    // makes ON the safe default) and only an explicit false silences.
    // OFF = the wiring builds nothing — zero I/O.
    val notifKnob = NotificationsKnob.load(knobFile)
    if (notifKnob.warning != null) logger.warn { "notifications knob $knobFile: ${notifKnob.warning}" }
    logger.info { "notifications knob: on=${notifKnob.on} (file=$knobFile)" }

    // B4's shadow-spine knob: read ONCE at boot, SHIPPED OFF. OFF is the
    // strict zero — the hub gets no tap and the daemon is byte-for-byte
    // the pre-B4 one. ON runs the staged spine over the hub's ACCEPTED
    // frames (the gate output — divergence isolates the fold path, never
    // the gates) and verdicts it against the live fold, per event, LOG
    // ONLY: the send path untouched (docs/u5-render-design.md 29/11).
    val spineShadowKnob = SpineShadowKnob.load(knobFile)
    if (spineShadowKnob.warning != null) logger.warn { "spine_shadow knob $knobFile: ${spineShadowKnob.warning}" }
    logger.info { "spine_shadow knob: on=${spineShadowKnob.on} (file=$knobFile)" }

    val stateDir = File(cfg.homeDir, "state")
    val shadowLog = ShadowLog(File(cfg.homeDir, "shadow"))
    val pythonState = File(File(cfg.baseDir, "hooks"), "state")
    val remote = { File(cfg.baseDir, "telegram-remote.json") }
    // BOTH throats, one chat: the commands lane and (when the config says
    // so) the firehose lane — the spectator/live-view renders ride their
    // OWN token+files, so a render flood can never mute a command
    val lanes = buildLanes(knob.mode, remote, pythonState)
    val send = DaemonSend.of(knob.mode, lanes.leg, lanes.firehose)
    val (leg, api) = lanes.leg to lanes.api
    if (knob.mode == SendMode.LIVE) {
        logger.info {
            "send LIVE: two-throat wiring — commands on the shared tg-cooldown/outbox.json, " +
                "renders on ${if (lanes.live?.leg === lanes.leg) "the SAME throat (no firehose_token)" else "the firehose throat (own files)"}"
        }
    }

    // B3b: the channel stack (client always; live view when the daemon owns
    // the send; poller only at the retirement knob)
    val stack = wireChannel(
        cfg,
        send,
        lanes,
        pythonState,
        pollKnob.on,
        eventBusOn = busKnob.on,
        metrics = metrics,
        notificationsOn = notifKnob.on,
        spineShadowOn = spineShadowKnob.on,
        otel = otelStack.tracker,
    )

    val clock = { System.currentTimeMillis() / MILLIS_PER_SECOND }
    // zconn's incidents are born once and read — they ride the painted leg
    // (3/12); without the carbon lane it IS the raw commands leg
    val zconnWatch = ZconnShadow(cfg.baseDir, stateDir, shadowLog, clock, pythonState, stack.carbonLeg)
    val hbZconn = File(stateDir, HB_ZCONN)
    val hbSpectator = File(stateDir, HB_SPECTATOR)

    // E2's scrape-time gauges: the lanes' real outboxes and cooldowns and
    // zconn's persisted state — read when Prometheus asks, never cached
    lanes.mainOutbox?.let { outbox -> metrics.outboxDepth(Lane.MAIN) { outbox.depth() } }
    lanes.fireOutbox?.let { outbox -> metrics.outboxDepth(Lane.FIREHOSE) { outbox.depth() } }
    lanes.mainCooldown?.let { cooldown -> metrics.cooldownActive(Lane.MAIN) { cooldown.active() } }
    lanes.fireCooldown?.let { cooldown -> metrics.cooldownActive(Lane.FIREHOSE) { cooldown.active() } }
    metrics.zconnDown { zconnWatch.downNow() }

    val zconn = Kap {
        withContext(MDCContext(mapOf(COMPONENT_KEY to WATCHER))) {
            val outcome = Kap.blocking { zconnWatch.pass() }.evalGraph()
            zconnWatch.speak(outcome)
            // E2: the episode machine's SPOKEN transitions — the same
            // notices the chat already receives, counted
            outcome.decisions.forEach { d ->
                when (d.decision) {
                    "down" -> metrics.zconnTransition(down = true)
                    "up" -> metrics.zconnTransition(down = false)
                }
            }
        }
    }
        .repeat(Schedule.spaced(Delay(cfg.interval)))
        .process(
            name = ProcessName(WATCHER),
            restart = RestartPolicy.exponential(base = RestartDelay(1.seconds)),
            heartbeatEvery = HeartbeatInterval(DEFAULT_HEARTBEAT_EVERY),
            onRestart = { attempt, error, delay ->
                logger.warn(error) {
                    "zconn cycle failed — restart ${attempt.value} in ${delay.value} (the convergence law)"
                }
            },
            onHeartbeat = { touch(hbZconn) },
        )

    runBlocking {
        val orchestrator = SpectatorOrchestrator(cfg.baseDir, pythonState, shadowLog, clock, this, send)
        val spectator = Kap { orchestrator.scan() }
            .repeat(Schedule.spaced(Delay(SPECTATOR_SCAN)))
            .process(
                name = ProcessName("spectator-orchestrator"),
                restart = RestartPolicy.exponential(base = RestartDelay(1.seconds)),
                heartbeatEvery = HeartbeatInterval(DEFAULT_HEARTBEAT_EVERY),
                onRestart = { attempt, error, delay ->
                    logger.warn(error) { "spectator scan failed — restart ${attempt.value} in ${delay.value}" }
                },
                onHeartbeat = { touch(hbSpectator) },
            )

        val zconnHandle = zconn.startIn(this)
        val spectatorHandle = spectator.startIn(this)

        // B3b: the channel client (degraded LOUD without the fork's host),
        // its keepalive, the live view (never-silence; LIVE sends only),
        // and — only when retire-python.nu flipped the knob — the poller
        val hbChannel = File(stateDir, HB_CHANNEL)
        val channelHandle = stack.client.asProcess(onHeartbeat = { touch(hbChannel) }).startIn(this)
        val pingHandle = stack.client.pingProcess().startIn(this)
        val liveHandle = stack.liveView?.asProcess(onHeartbeat = { touch(File(stateDir, HB_LIVE_VIEW)) })?.startIn(this)
        // v2 §4: the progress pings' own 5s cadence, next to the 3s tick
        val livePingHandle = stack.liveView
            ?.pingProcess(onHeartbeat = { touch(File(stateDir, HB_LIVE_VIEW)) })
            ?.startIn(this)
        // B4's shadow spine (knob ON only): the collector rides the same
        // scope as the firehoseProbe — a long-lived flow collector, never a
        // lifecycle Process (its death is the daemon's, launchd's restart
        // covers it). LOG ONLY: a divergence is one WARN, never a broken turn.
        stack.spineShadow?.let { accepted ->
            launch {
                SpineShadow(accepted).run(
                    logInfo = { line -> logger.info { line } },
                    logWarn = { line -> logger.warn { line } },
                )
            }
        }
        val pollerHandle = stack.poller
            ?.asProcess(
                config = { dev.lattenero.bot.transport.TgConfig.load(File(cfg.baseDir, "telegram-remote.json")) },
                onHeartbeat = { touch(File(stateDir, HB_POLLER)) },
            )
            ?.startIn(this)
        // THE RENDER BOT'S OWN INTAKE (2/12): a callback_query belongs to the
        // bot that SENT the message — the firehose's buttons (📸, CoT, boxes,
        // card lanes) need their own getUpdates. Callback-only, bot-bound
        // offset, null without the split.
        val firePollerHandle = stack.firePoller
            ?.asProcess(
                config = {
                    dev.lattenero.bot.transport.TgConfig.load(File(cfg.baseDir, "telegram-remote.json")).firehose
                },
                onHeartbeat = { touch(File(stateDir, HB_POLLER_FIRE)) },
            )
            ?.startIn(this)
        // 🔔 the notifications' watcher: the store's transitions, one pass
        // per daemon tick, its own heartbeat (null with the knob off)
        val notifHandle = stack.notifs
            ?.watcher
            ?.asProcess(cfg.interval, onHeartbeat = { touch(File(stateDir, HB_NOTIFS)) })
            ?.startIn(this)
        // M4: the GLOBAL task notifier — ANY task's end speaks, subscribed or
        // not; its own cadence and heartbeat (null with the knob off)
        val globalHandle = stack.notifs
            ?.global
            ?.asProcess(GLOBAL_NOTICE_EVERY, onHeartbeat = { touch(File(stateDir, HB_GLOBAL)) })
            ?.startIn(this)
        // 🧭 the ANY-TASK watcher (14/11): its OWN channel connection (foreign
        // tasks never reach the live card) + the reconciliation pass — one
        // tick each, one heartbeat file (null without a live send)
        val anyTaskClient = stack.interventions
            ?.client
            ?.asProcess(onHeartbeat = { touch(File(stateDir, HB_INTERVENTIONS)) })
            ?.startIn(this)
        val anyTaskHandle = stack.interventions
            ?.notifs
            ?.asProcess(cfg.interval, onHeartbeat = { touch(File(stateDir, HB_INTERVENTIONS)) })
            ?.startIn(this)
        // 🔋 the QUOTA WATCHER (audit item 5): its own cadence (the knob's
        // minutes), its own heartbeat; null with the `quota_watch` knob off.
        stack.quotaWatch
            ?.asProcess(onHeartbeat = { touch(File(stateDir, HB_QUOTA)) })
            ?.startIn(this)
        // M2: the pump's effect worker — the ONLY place a frame's Telegram
        // send, channel query or queue drain can block; the reader never does.
        // kap 5.4.0's KapProcess owns the drain (handler + budget + isolation).
        stack.streamEffects
            .asProcess(
                handler = stack.runStreamEffect,
                restart = RestartPolicy.exponential(base = RestartDelay(1.seconds)),
                heartbeatEvery = DEFAULT_HEARTBEAT_EVERY,
                onHeartbeat = { touch(File(stateDir, HB_EFFECTS)) },
            )
            .startIn(this)
        logger.info {
            val view = if (liveHandle != null) "on" else "off"
            val poll = if (pollerHandle != null) "ON" else "off"
            val anyTask = if (anyTaskHandle != null && anyTaskClient != null) "on" else "off"
            "channel wired: client=on socket=${File(cfg.baseDir, "daemon-local.sock").path} " +
                "liveView=$view poller=$poll anyTask=$anyTask"
        }

        // Python's register_bot_menu: with the poller ON the daemon owns the
        // phone, so the «/» menu must be OUR eight — never Python's leftovers
        if (pollerHandle != null) {
            launch { registerTelegramMenu(cfg, api, logger, stack.palette) }
            // M1: the usage ranking's edge — re-registers ONLY when the order
            // really moved (one setMyCommands per real change, never a flood)
            val paletteRefresher = dev.lattenero.bot.daemon.palette.PaletteRefresher(
                store = stack.palette,
                register = { ranked ->
                    val tgCfg = dev.lattenero.bot.transport.TgConfig.load(File(cfg.baseDir, "telegram-remote.json"))
                    val menuApi = api ?: dev.lattenero.bot.transport.TgApi({ tgCfg })
                    try {
                        dev.lattenero.bot.channel.BotMenu.register(menuApi, tgCfg, ranked)
                    } finally {
                        if (api == null) menuApi.close()
                    }
                },
            )
            paletteRefresher
                .asProcess(PALETTE_REFRESH_EVERY, onHeartbeat = { touch(File(stateDir, HB_PALETTE)) })
                .startIn(this)
        }

        // the outbox drain (Python's poller used to do this; retired with it):
        // BOTH lanes' piles flush on their own pace — 1 msg/s, stopped at a
        // window — so a parked message is a DELAY, never a loss
        val outboxDrain = Kap { lanes.flush() }
            .repeat(Schedule.spaced(Delay(OUTBOX_DRAIN_EVERY)))
            .process(
                name = ProcessName("outbox-drain"),
                restart = RestartPolicy.exponential(base = RestartDelay(1.seconds)),
                onRestart = { attempt, error, delay ->
                    logger.warn(error) { "outbox drain failed — restart ${attempt.value} in ${delay.value}" }
                },
            )
            .startIn(this)

        // the firehose lane's boot probe: a fresh bot that was never /started
        // answers 403 on every send — diagnosable from the FIRST minutes
        if (knob.mode == SendMode.LIVE && lanes.live?.leg === lanes.firehose && lanes.firehose !== lanes.leg) {
            launch { firehoseProbe(lanes.live!!, logger) }
        }

        // THE BOOT DEFAULT LADDER (the owner's 11/11: at daemon boot/reload
        // the first plan WITH tokens in HIS order applies itself — only
        // changes and failures speak). One coroutine, the firehoseProbe
        // pattern: a crash is one log line, never a boot's death.
        stack.bootLadder.let { run -> launch { bootStep("boot default ladder", run, logger) } }

        // THE BOOT RE-ATTACH (24/11, the mirror-blind wedge's missing half):
        // a restart mid-turn seals the pre-restart card and a RUNNING turn
        // never re-births it — the phone went 46 minutes without a card. This
        // step subscribes the airing conversation again, so the fork's burst
        // re-states the content and the normal birth path hands the card back.
        stack.bootReattach.let { run -> launch { bootStep("boot re-attach", run, logger) } }

        val root = coroutineContext[Job]
        Runtime.getRuntime().addShutdownHook(
            Thread {
                zconnHandle.stop()
                spectatorHandle.stop()
                outboxDrain.stop()
                pollerHandle?.stop()
                firePollerHandle?.stop()
                notifHandle?.stop()
                liveHandle?.stop()
                pingHandle.stop()
                channelHandle.stop()
                metricsServer?.stop(SERVER_STOP_DELAY) // the /metrics listener dies with the daemon
                otelStack.close() // the batch's last export lands before the JVM dies
                stack.bus?.close() // in-flight bus reply reads die with the daemon
                stack.client.close() // unblocks the session's read so the process can end
                api?.close() // the live leg's client — no sends outlive the daemon
                root?.cancel() // the per-turn spectators must not hang the exit
            },
        )
        try {
            coroutineScope {
                listOf(
                    zconnHandle to WATCHER,
                    spectatorHandle to "spectator-orchestrator",
                    channelHandle to "channel",
                ).forEach { (h, name) ->
                    launch {
                        try {
                            h.await()
                        } catch (e: ProcessStoppedException) {
                            logger.info(e) { "$name stopped — shutting down" }
                        } catch (e: ProcessExhaustedException) {
                            when (name) {
                                // the channel is DEGRADED-BY-DESIGN when the fork's
                                // host is down: exhaustion is a loud log line, never
                                // the death of the daemon that still owns the SENDS
                                "channel" -> logger.error(e) {
                                    "channel exhausted — degraded (sends/watchers keep flowing)"
                                }

                                else -> {
                                    logger.error(e) { "$name exhausted — exiting 1 so launchd restarts the ring" }
                                    exitProcess(1)
                                }
                            }
                        }
                    }
                }
            }
            logger.info { "watchers finished — shutting down" }
        } finally {
            root?.cancel()
        }
    }
}


/**
 * Python's register_bot_menu: with the poller ON the daemon owns the
 * phone, so Telegram's «/» menu must be OUR eight — never Python's
 * leftovers. Best-effort: a Telegram hiccup logs a line and moves on.
 */
private suspend fun registerTelegramMenu(
    cfg: DaemonConfig,
    api: dev.lattenero.bot.transport.TgApi?,
    logger: io.github.oshai.kotlinlogging.KLogger,
    palette: dev.lattenero.bot.daemon.palette.PaletteStore,
) {
    val tgCfg = dev.lattenero.bot.transport.TgConfig.load(File(cfg.baseDir, "telegram-remote.json"))
    val menuApi = api ?: dev.lattenero.bot.transport.TgApi({ tgCfg })
    // M1: the menu the OWNER's usage ranks — a fresh install is the canonical order
    val ranked = palette.ranked()
    val ok = dev.lattenero.bot.channel.BotMenu.register(menuApi, tgCfg, ranked)
    if (ok) palette.markRegistered(PaletteOrder(ranked.map { it.name }))
    logger.info {
        "telegram menu ${if (ok) "registered" else "FAILED to register"}: " +
            ranked.joinToString(" ") { "/${it.name}" } +
            " — ${ranked.size} commands (usage-ranked)"
    }
    if (api == null) menuApi.close()
}

/**
 * B2a's boot proof: one read-only getMe through the REAL transport —
 * token, Ktor client, API path — with zero side effects. The daemon
 * never FAILS to start on a Telegram hiccup (the watchers are readers,
 * not senders); the line in daemon.jsonl is the artifact. The token
 * never reaches a log (TgApi redacts every message).
 */
private suspend fun transportSelftest(baseDir: File, logger: io.github.oshai.kotlinlogging.KLogger) {
    val cfg = dev.lattenero.bot.transport.TgConfig.load(File(baseDir, "telegram-remote.json"))
    if (!cfg.configured) {
        logger.warn { "transport selftest skipped: not configured (enabled/token/chat_id)" }
        return
    }
    dev.lattenero.bot.transport.TgApi({ cfg }).use { api ->
        val r = dev.lattenero.bot.transport.Selftest(api).run()
        if (r.ok) {
            logger.info { "transport selftest OK: bot=@${r.username} id=${r.botId}" }
        } else {
            logger.warn { "transport selftest FAILED: ${r.error}" }
        }
    }
}

/**
 * The mtime IS the clock — the hb-* file family, one beat regardless of
 * cycle progress. The beat never kills anything: kap-fs's [Heartbeat]
 * carries the silent-by-design law (a missed beat is the healer's signal).
 */
private fun touch(file: File) {
    Heartbeat(file).beat()
}

// A BOOT STEP's crash is one log line, never a boot's death (the firehoseProbe pattern).
@Suppress("TooGenericExceptionCaught")
private suspend fun bootStep(
    what: String,
    run: suspend () -> Unit,
    logger: io.github.oshai.kotlinlogging.KLogger,
) {
    try {
        run()
    } catch (e: CancellationException) {
        throw e // cancellation is not a step failure — the cancelled job keeps cancelling
    } catch (e: Exception) {
        logger.warn(e) { "$what crashed — one line, never a boot's death" }
    }
}

/**
 * The firehose lane's boot probe: a bot the owner never /started answers
 * 403 to EVERY send — the LOUD warn makes the cause readable in the first
 * minutes instead of a pile of parked renders.
 */
@Suppress("TooGenericExceptionCaught", "ReturnCount") // a probe never raises: the lane fails loud, the daemon lives
private suspend fun firehoseProbe(
    lane: dev.lattenero.bot.daemon.send.LiveLane,
    logger: io.github.oshai.kotlinlogging.KLogger,
) {
    val cfg = lane.config()
    if (!cfg.configured) return
    try {
        lane.api.call(
            "getChat",
            kotlinx.serialization.json.buildJsonObject { put("chat_id", cfg.chatId) },
        )
        logger.info { "firehose lane probe OK — the firehose bot talks to the chat" }
    } catch (e: CancellationException) {
        throw e // cancellation is not a probe failure — the cancelled job keeps cancelling
    } catch (e: dev.lattenero.bot.transport.TgHttpException) {
        if (e.code == NOT_STARTED_403) {
            logger.warn {
                "firehose lane rejected (403) — did the owner /start the firehose bot? " +
                    "Every render send will park in outbox-firehose.json until then"
            }
        } else {
            logger.warn { "firehose lane probe failed: ${e.message}" }
        }
    } catch (e: Exception) {
        logger.warn { "firehose lane probe failed: ${e.message}" }
    }
}

private const val HB_ZCONN = "hb-zconn-shadow"

/** Telegram's 403: the bot was never /started by the chat's user. */
private const val NOT_STARTED_403 = 403

/** HttpServer.stop's grace (seconds) — a scrape in flight gets to finish. */
private const val SERVER_STOP_DELAY = 0
private const val HB_SPECTATOR = "hb-spectator"
private const val HB_CHANNEL = "hb-channel"
private const val HB_LIVE_VIEW = "hb-live-view"
private const val HB_POLLER = "hb-poller"
private const val HB_POLLER_FIRE = "hb-poller-firehose"
private const val HB_NOTIFS = "hb-subagent-notifs"
private const val HB_INTERVENTIONS = "hb-interventions"
private const val HB_PALETTE = "hb-palette"
private const val HB_EFFECTS = "hb-stream-effects"
private const val HB_GLOBAL = "hb-global-notices"
private const val HB_QUOTA = "hb-quota-watch"
private const val COMPONENT_KEY = "component"
private val DEFAULT_HEARTBEAT_EVERY = 30.seconds
private val SPECTATOR_SCAN = 2.seconds
private val OUTBOX_DRAIN_EVERY = 15.seconds

/** M1's palette refresh cadence — a ranking move rides at most this late. */
private val PALETTE_REFRESH_EVERY = 5.minutes

/** M4's global notice cadence — the tasks-index is polled at this pace. */
private val GLOBAL_NOTICE_EVERY = 5.seconds
private const val MILLIS_PER_SECOND = 1000.0
