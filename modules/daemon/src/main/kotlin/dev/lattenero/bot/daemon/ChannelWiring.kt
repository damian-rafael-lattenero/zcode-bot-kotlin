@file:Suppress("TooManyFunctions") // the wiring's breadth: the stack's every piece + the mirror's register leg

package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.AcceptedFrame
import dev.lattenero.bot.channel.Ack
import dev.lattenero.bot.channel.SHADOW_BUFFER
import dev.lattenero.bot.channel.BotCommands
import dev.lattenero.bot.channel.BotReply
import dev.lattenero.bot.channel.BrainCommands
import dev.lattenero.bot.channel.CarbonCard
import dev.lattenero.bot.channel.CarbonDoc
import dev.lattenero.bot.channel.CarbonText
import dev.lattenero.bot.channel.ChannelClient
import dev.lattenero.bot.channel.DeployCommand
import dev.lattenero.bot.channel.DeployPicks
import dev.lattenero.bot.channel.FileMenu
import dev.lattenero.bot.channel.FileTaps
import dev.lattenero.bot.channel.VoiceTranscribe
import dev.lattenero.bot.channel.ChannelOps
import dev.lattenero.bot.channel.ChannelQuery
import dev.lattenero.bot.channel.ChannelSpec
import dev.lattenero.bot.channel.ClientFrame
import dev.lattenero.bot.channel.ConfigOptionsUpdate
import dev.lattenero.bot.channel.GiftsMenu
import dev.lattenero.bot.channel.InboundAttachment
import dev.lattenero.bot.channel.InboundAnswer
import dev.lattenero.bot.channel.InboundReceipt
import dev.lattenero.bot.channel.InboundUpdate
import dev.lattenero.bot.channel.ConnSeqFloor
import dev.lattenero.bot.channel.LastPrompt
import dev.lattenero.bot.channel.LiveHub
import dev.lattenero.bot.channel.LiveOrphanStore
import dev.lattenero.bot.channel.LivePublisher
import dev.lattenero.bot.channel.LiveTelegram
import dev.lattenero.bot.channel.MenuMirrorRefresher
import dev.lattenero.bot.channel.ModeMenu
import dev.lattenero.bot.channel.PlanQuota
import dev.lattenero.bot.channel.PngRender
import dev.lattenero.bot.channel.PngShots
import dev.lattenero.bot.channel.Poller
import dev.lattenero.bot.channel.KimiQuota
import dev.lattenero.bot.channel.OpencodeQuota
import dev.lattenero.bot.channel.QuotaDirect
import dev.lattenero.bot.channel.QueryAnswer
import dev.lattenero.bot.channel.SealFacts
import dev.lattenero.bot.channel.ServerFrame
import dev.lattenero.bot.channel.SteerAnswer
import dev.lattenero.bot.channel.SteerDelivery
import dev.lattenero.bot.channel.isSubagentSession
import dev.lattenero.bot.channel.subagentSessionId
import dev.lattenero.bot.channel.TasksHistory
import dev.lattenero.bot.channel.ToolLive
import dev.lattenero.bot.channel.UnixSocketTransport
import dev.lattenero.bot.channel.QueuedText
import dev.lattenero.bot.channel.QuestionBoard
import dev.lattenero.bot.channel.VerbositySetting
import dev.lattenero.bot.contracts.PyText
import dev.lattenero.bot.contracts.ShadowDecision
import dev.lattenero.bot.daemon.bus.BusProducer
import dev.lattenero.bot.daemon.bus.BusSink
import dev.lattenero.bot.daemon.bus.PromptTap
import dev.lattenero.bot.daemon.bus.activePromptContext
import dev.lattenero.bot.daemon.brain.BrainEndpoint
import dev.lattenero.bot.daemon.brain.brainGateway
import dev.lattenero.bot.daemon.history.LIVE_VERBS
import dev.lattenero.bot.daemon.history.SEQUENCE_LINE_DIFFER
import dev.lattenero.bot.daemon.history.TasksHistoryIo
import dev.lattenero.bot.daemon.effects.StreamEffect
import kap.Backpressure
import kap.Convergence
import kap.converge
import kap.evalGraph
import kap.ItemBudget
import kap.Kap
import kap.KapProcess
import kap.MailboxEvent
import kap.MailboxName
import kap.SlotCount
import kap.Timeout
import kap.timeout
import dev.lattenero.bot.daemon.metrics.AttachClock
import dev.lattenero.bot.daemon.metrics.HandlerVerb
import dev.lattenero.bot.daemon.metrics.Metrics
import dev.lattenero.bot.daemon.metrics.NoopMetrics
import dev.lattenero.bot.daemon.metrics.STALL_LINE_MS
import dev.lattenero.bot.daemon.metrics.TurnMetricsTap
import dev.lattenero.bot.daemon.otel.TurnSpanTracker
import dev.lattenero.bot.daemon.notifications.InterventionsNotifs
import dev.lattenero.bot.daemon.notifications.InterventionsWatch
import dev.lattenero.bot.daemon.notifications.NotificationsWire
import dev.lattenero.bot.daemon.notifications.SubagentNotifs
import dev.lattenero.bot.daemon.palette.PaletteStore
import dev.lattenero.bot.daemon.notifications.WatchOps
import dev.lattenero.bot.daemon.nuclear.MacProcessEdge
import dev.lattenero.bot.daemon.nuclear.NuclearLadder
import dev.lattenero.bot.daemon.queue.InboundQueue
import dev.lattenero.bot.daemon.send.DaemonSend
import dev.lattenero.bot.daemon.send.LaneFiles
import dev.lattenero.bot.daemon.send.SendKnob
import dev.lattenero.bot.daemon.send.SendLanes
import dev.lattenero.bot.daemon.send.SendLeg
import dev.lattenero.bot.daemon.send.SendLegs
import dev.lattenero.bot.daemon.shadow.TimeIso
import dev.lattenero.bot.daemon.spectator.ToolBox
import dev.lattenero.bot.transport.Cooldown
import dev.lattenero.bot.transport.LastPh
import dev.lattenero.bot.transport.TgApi
import dev.lattenero.bot.transport.TgConfig
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** The boot re-attach's target: the bot's own conversation (id + its workspace). */
internal data class ReattachTarget(val taskId: String, val workspacePath: String)

/**
 * Pure: the bot's OWN conversation out of its status answer (the /status
 * card's source). Null = no active conversation, or a torn/foreign shape —
 * both mean the same thing at boot: nothing to re-attach.
 */
@Suppress("ReturnCount") // one guard per wire shape — the parser's own law
internal fun activeConversationOf(statusJson: String?): ReattachTarget? {
    val status = statusJson
        ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
        ?: return null
    val context = status["context"] as? JsonObject ?: return null
    val taskId = (context["activeTaskId"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: return null
    val workspacePath = (context["workspacePath"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        ?: return null
    return ReattachTarget(taskId, workspacePath)
}

/** Pure: the fork's ActiveTaskIds answer (a JSON array of ids) → the airing set. A torn shape is empty. */
internal fun runningTaskIdsOf(runningJson: String?): Set<String> {
    val array = runningJson
        ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonArray
        ?: return emptySet()
    return array.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { id -> id.isNotBlank() } }.toSet()
}

/**
 * The boot's recovery plan: [own] is the bot's own conversation (it earns the
 * card, and only while airing); [airing] is EVERY conversation with a turn in
 * flight — each one is re-subscribed and its pending questions re-read, so a
 * question asked while the daemon was DOWN still reaches the phone.
 */
internal data class BootRecovery(val own: ReattachTarget?, val airing: Set<String>)

/** Pure: [statusJson] = the bot's status answer, [runningJson] = the fork's ActiveTaskIds reply. */
internal fun bootRecoveryOf(statusJson: String?, runningJson: String?): BootRecovery {
    val active = activeConversationOf(statusJson)
    val airing = runningTaskIdsOf(runningJson)
    return BootRecovery(own = active?.takeIf { it.taskId in airing }, airing = airing)
}

/** What [wireChannel] answers: the built pieces Main starts as Processes. */
internal class ChannelStack(
    val client: ChannelClient,
    val liveView: LivePublisher?,
    val poller: Poller?,
    /**
     * THE RENDER BOT'S OWN INTAKE (2/12): a callback_query belongs to the bot
     * that SENT the message — without this pump every button on a firehose
     * message (📸, CoT, box, card lanes) is dead. Callback-only; null without
     * the split.
     */
    val firePoller: Poller? = null,
    val hub: LiveHub,
    /** U1b's producer — null with the `event_bus` knob off (zero I/O). */
    val bus: BusProducer? = null,
    /** 🔔 the notifications bundle (subagent watcher + global task notifier) — null with the knob off. */
    val notifs: NotificationsWire.NotifTaps? = null,
    /**
     * THE BOOT DEFAULT LADDER (the owner's 11/11): ONE run at boot — the
     * first plan WITH tokens in HIS order applies itself to the
     * conversation; only changes and failures speak. Launched by Main as
     * its own coroutine (the firehoseProbe pattern), never a daemon's
     * lifecycle process.
     */
    val bootLadder: suspend () -> Unit = {},
    /** 🧭 the any-task watcher (14/11) — null without a live send (nothing to deliver). */
    val interventions: Interventions? = null,
    /** M1: the palette's persisted ledger + registered order (Main's boot and refresher read it). */
    val palette: PaletteStore,
    /** M2: the pump's bounded effect mailbox — Main runs its worker. */
    val streamEffects: KapProcess<StreamEffect>,
    /** M2: the effects' interpreter (the wiring's closures) — the worker's only body. */
    val runStreamEffect: suspend (StreamEffect) -> Unit,
    /** 🔋 the quota watcher (audit item 5) — null with the `quota_watch` knob off. */
    val quotaWatch: QuotaWatch? = null,
    /**
     * B4: the hub's accepted-frame receipts — null with the `spine_shadow`
     * knob off (zero shadow work). Main collects it through [SpineShadow]'s
     * verdict machine (log only, the send path untouched).
     */
    val spineShadow: Flow<AcceptedFrame>? = null,
    /**
     * THE BOOT RE-ATTACH (24/11, the mirror-blind wedge's missing half): a
     * daemon restart mid-turn seals the pre-restart card and a RUNNING turn
     * never re-births it — the phone sat 46 minutes without a card (measured
     * live: the owner read the silence as a frozen bot). Once connected, if
     * the bot's own conversation is AIRING, subscribe it again: the fork's
     * subscribe burst re-states the in-flight content and the normal birth
     * path hands the card back. Nothing running = nothing to re-birth.
     */
    val bootReattach: suspend () -> Unit = {},
    /**
     * THE MAIN LANE, PAINTED (3/12): the born-once notices that ride the
     * commands leg (zconn's incidents) as carbon cards — the SAME lane the
     * channel's own speak uses. Main hands it to the zconn watcher; a failed
     * render falls back to the leg's text.
     */
    val carbonLeg: SendLeg = SendLegs.NONE,
)

/**
 * The any-task watcher's two pieces: its OWN channel connection (the
 * foreign-task traffic never reaches the live card) and the pass machine
 * that reconciles the followed set every tick.
 */
internal class Interventions(
    val client: ChannelClient,
    val notifs: InterventionsNotifs,
)

/**
 * The seq-gap rule (§3.3), CONNECTION-SCOPED (14/11): `seq` is monotonic
 * per connection and SHARED by every subscription on it (other tasks'
 * events and keepalives consume it too), so the gap verdict reads
 * [ConnSeqFloor] — everything the wire delivered — never the watched
 * task's own [dev.lattenero.bot.channel.TurnLive.lastSeq] (the per-task
 * read called the other subscriptions' traffic a lost-event GAP 1095
 * times in one day and every false resync wiped the live windows
 * mid-stream). A real jump still means events were lost in a reconnect
 * and the stream NEVER replays: the live view re-baselines (the lost CoT
 * stays lost); the turn's final answer is safe — it comes from the
 * taskSnapshot at task_complete.
 */
internal suspend fun feedAndResync(hub: LiveHub, floor: ConnSeqFloor, frame: ServerFrame.StreamEvent, nowMs: Long) {
    if (floor.admit(frame.seq)) {
        logger.warn {
            "channel seq GAP -> ${frame.seq} on ${frame.taskId}: events lost on the " +
                "connection (continuous, no replay) — the live view re-baselines"
        }
        hub.resync(frame.taskId)
    }
    hub.apply(frame, nowMs, SEQUENCE_LINE_DIFFER)
}



/**
 * /quota's DIRECT rung, wired — PROVIDER-AWARE (owner's 3/11: «I am
 * using the open code api… I would like it to show me the available
 * limits of opencode go» [translated]; Kimi joined on 9/12). The active
 * conversation's providerId decides the meter: an OpenCode provider gets
 * its OWN `/usage` windows ([OpencodeQuota]), a Kimi one its `/usages`
 * pools ([KimiQuota]) — both keys ride the app's provider_config.json —
 * anything else keeps the z.ai monitor endpoint (Python's _quota_api_key
 * path: config.providerConfigRules.providerRules[] → config.access, type
 * zhipu-coding-plan-api-key). Both files share the rules' shape, so the
 * legacy hook snapshot stays as the fallback reader. Every failure — no
 * file, no key, dead network, bad shape — is the rung's honest null and
 * the commands' ladder falls through; a THROWN one is caught there too.
 * The keys never log: they ride the fetch's header only.
 */
private fun quotaDirectRung(cfg: DaemonConfig): suspend (String?) -> String? = { providerId ->
    val providerJson = providerConfigText(cfg, PROVIDER_CONFIG_FILES)
    val json = providerJson()
    when {
        providerId != null && json != null && KimiQuota.isKimiProvider(json, providerId) ->
            KimiQuota.report(
                providerJson = providerJson,
                providerId = providerId,
                fetch = { url, token -> quotaBearerGet(url, token, service = "kimi") },
            )
        providerId != null && json != null && OpencodeQuota.isOpenCodeProvider(json, providerId) ->
            OpencodeQuota.report(
                providerJson = providerJson,
                providerId = providerId,
                fetch = { url, token -> quotaBearerGet(url, token, headers = OPENCODE_HEADERS, service = "opencode") },
            )
        else ->
            QuotaDirect.report(
                providerJson = providerConfigText(cfg, ZAI_CONFIG_FILES),
                fetch = { url, token -> zaiQuotaGet(url, token) },
            )
    }
}

/**
 * THE /plan ROWS' STRUCTURED RUNG (the owner's 11/11: the quota BESIDE
 * each plan name): the argument is a plan's providerId, the answer its
 * normalized [PlanQuota.Mark] — ONLY the OpenCode family (the fork frame
 * cannot answer it: no planKind hint exists), the z.ai plans ride the
 * cap-gated frame. Every failure — no file, no key, dead network, bad
 * shape — is the rung's honest null (the caller's ❔), ONE attempt.
 */
// any failure IS the null verdict (the ❔ is the honest read) — QuotaDirect.report's own law
@Suppress("TooGenericExceptionCaught", "SwallowedException")
private fun directQuotaMarkRung(cfg: DaemonConfig): suspend (String?) -> PlanQuota.Mark? = { providerId ->
    val pid = providerId?.takeIf { it.isNotEmpty() }
    val json = pid?.let { providerConfigText(cfg, PROVIDER_CONFIG_FILES)() }
    val target = if (json != null) OpencodeQuota.resolve(json, pid) else null
    when {
        target == null -> null
        else -> try {
            quotaBearerGet(target.url, target.key, headers = OPENCODE_HEADERS, service = "opencode")
        } catch (e: CancellationException) {
            throw e // cancellation is not a quota failure: the cancelled job keeps cancelling
        } catch (e: Exception) {
            null // the ❔ is the honest verdict — nothing raw flies to the owner
        }?.let { raw -> OpencodeQuota.parse(raw)?.let(PlanQuota::fromOpencode) }
    }
}

/** The provider config's reader: the first existing candidate file, its text (or null). */
private fun providerConfigText(cfg: DaemonConfig, names: List<String>): () -> String? = {
    names.asSequence()
        .mapNotNull { name ->
            runCatching { File(cfg.baseDir, name).takeIf { it.isFile }?.readText() }.getOrNull()
        }
        .firstOrNull()
}

/** The app's live provider config first (3/11), the hook's legacy snapshot after. */
private val PROVIDER_CONFIG_FILES = listOf("v2/provider_config.json", "hooks/bot-provider.json")

/** z.ai's coding-plan key lives in the hook's snapshot; the live config is the fallback. */
private val ZAI_CONFIG_FILES = listOf("hooks/bot-provider.json", "v2/provider_config.json")

/**
 * The provider's OWN last refusal (audit item 5's 1310/429 leg): the zconn
 * tracker records the reason that took the connection down; only a
 * LIMIT-shaped reason is quota news (a socket error is not the provider
 * saying «no»). A missing/corrupt file is silence, never an invented alert.
 */
private fun providerLimitReason(stateDir: File): () -> String? = {
    runCatching {
        val file = File(stateDir, "zconn.json")
        if (!file.exists()) return@runCatching null
        val root = Json.parseToJsonElement(file.readText()) as? JsonObject ?: return@runCatching null
        val reason = (root["reason"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: return@runCatching null
        val lower = reason.lowercase()
        reason.takeIf {
            lower.contains("1310") || lower.contains("429") || lower.contains("quota") || lower.contains("limit")
        }
    }.getOrNull()
}

/**
 * OpenCode's edge sits behind Cloudflare (error 1010 without a
 * browser-ish signature — measured 3/11): the app's own UA/version
 * headers are the pass. Nothing secret rides here — the key goes in the
 * Authorization header, never in these values.
 */
private val OPENCODE_HEADERS = mapOf(
    "User-Agent" to "ZCode/3.12.1",
    "X-ZCode-App-Version" to "3.12.1",
)



/**
 * B3b's composition. The channel CLIENT always runs (degraded LOUD while
 * the fork's host is not deployed — the socket exists only when the fork
 * is). The LIVE VIEW runs only when the daemon owns the send (its birth
 * message and the command replies are SENDS — in shadow/dry-run Python
 * speaks and a second speaker is a duplicate). The POLLER runs only when
 * the `poll` knob is on (ADR-001's single reader — retire-python.nu is
 * the only thing that flips it). The final render rides the spectator's
 * own renderer, INJECTED so the channel module never depends on daemon.
 */
@Suppress(
    "LongMethod",
    "CyclomaticComplexMethod",
    // the stream callback's tracer rethrows EVERY exception (the session's
    // restart policy owns the recovery — M0 only makes the failure visible)
    "TooGenericExceptionCaught",
    "ThrowsCount",
) // wiring breadth: the stack's every piece, one home
internal fun wireChannel(
    cfg: DaemonConfig,
    send: DaemonSend,
    lanes: SendLanes,
    pythonState: File,
    pollOn: Boolean,
    /** U1b: the `event_bus` knob, read once at boot — OFF means the producer is never built. */
    eventBusOn: Boolean = false,
    /** E2: the `metrics` knob's facade — the no-op when OFF (zero cost, byte-identical daemon). */
    metrics: Metrics = NoopMetrics,
    /** 🔔 the owner's key-moment notifications — read once at boot in Main; OFF builds nothing. */
    notificationsOn: Boolean = false,
    /**
     * B4: the `spine_shadow` knob, read once at boot — OFF (the shipped
     * state) builds no tap and no collector; the hub is the pre-B4 one,
     * byte for byte. ON hands the hub a receipt tap and exposes the flow
     * Main collects through [SpineShadow].
     */
    spineShadowOn: Boolean = false,
    /** E3: the span tracker — null with the `otel` knob off (zero cost, byte-identical daemon). */
    otel: TurnSpanTracker? = null,
    /** M1: the palette's own store — the command tap's counter and the registered order. */
    palette: PaletteStore = PaletteStore(File(cfg.homeDir, "command-usage.json")),
): ChannelStack {
    // B4's shadow tap: the knob ON hands the hub a sink that publishes the
    // accepted frames (the gate output, the fold's own post-state riding)
    // into the flow the collector folds — the OFF default leaves the hub
    // byte-identical (the tap is a null check). The buffer drops the
    // OLDEST receipt under overflow: the shadow may lag, it may never gate
    // the send path.
    val shadowFlow = if (spineShadowOn) {
        MutableSharedFlow<AcceptedFrame>(
            replay = 0,
            extraBufferCapacity = SHADOW_BUFFER,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    } else {
        null
    }
    val hub = LiveHub(shadowTap = shadowFlow?.let { flow -> { frame: AcceptedFrame -> flow.tryEmit(frame) } })
    val tokenFile = File(cfg.baseDir, ChannelSpec.TOKEN_FILENAME)
    val socketFile = File(cfg.baseDir, ChannelSpec.SOCKET_FILENAME)
    val remote = File(cfg.baseDir, "telegram-remote.json")

    // THE BOARD'S OWN STORE (the restart's memory, measured 4/11): one JSON
    // in the daemon's own state dir — after a restart the old cards keep
    // working and the fork's re-announcements dedupe into them. LastPrompt's
    // exact construction pattern.
    val questionStore = FileQuestionBoardStore(File(File(cfg.homeDir, "state"), QUESTION_BOARD_FILE))

    // THE COMMANDS LANE'S RICH THROAT (24/11): the SAME api + shared
    // cooldown the questions ride — the Bot API 10.1 envelope for the
    // table-shaped answers. Null (SHADOW/DRY-RUN, spent window, rejection)
    // sends the caller to its HTML fallback, never to a second dialect.
    val commandsTelegram: LiveTelegram? = lanes.api?.let { api ->
        LiveTelegram(
            api = api,
            cooldown = Cooldown(readFile = { File(pythonState, LaneFiles.COOLDOWN).takeIf { it.exists() } }),
        )
    }

    // THE CARBON LANE (the owner, 3/12: «every possible message in the main
    // bot that is not the firehose I want to be png carbon images»
    // [translated]): a born-once main-lane message is PAINTED — [CarbonText]
    // shapes the card, silicon renders it, the main bot's own token sends the
    // photo(s). The `carbon` knob is read ONCE at boot, ON by the owner's
    // order; SHADOW/DRY-RUN have no api and stay text (the comparator's
    // parity is the words). A failed render never loses the words: every
    // caller falls back to its text leg.
    val carbonKnob = OnOffKnob.load(File(cfg.homeDir, SendKnob.FILE_NAME), OnOffKnob.CARBON)
    if (carbonKnob.warning != null) logger.warn { "carbon knob ${SendKnob.FILE_NAME}: ${carbonKnob.warning}" }
    // THE DESIGNED PRESS (3/12): Chrome + Shiki render the cards AND the
    // unified diff view; a missing stack leaves silicon as the honest fallback
    val htmlPress: HtmlPress? = HtmlPress(
        node = HtmlPress.NODE,
        script = File(File(cfg.homeDir, HtmlPress.TOOL_DIR), HtmlPress.SCRIPT),
        chrome = HtmlPress.CHROME,
        tmpDir = File(cfg.homeDir, "state"),
    ).takeIf { it.available() }
    val carbonLane: CarbonLane? = if (carbonKnob.on) {
        lanes.api?.let { api ->
            CarbonLane(
                press = PngPress(tmpDir = File(cfg.homeDir, "state")),
                html = htmlPress,
                upload = { fields, file -> api.upload("sendPhoto", fields, "photo", file) },
                uploadAlbum = { fields, files -> api.uploadAlbum("sendMediaGroup", fields, files) },
                chatId = {
                    val chat = TgConfig.load(remote).chatId
                    (chat as? JsonPrimitive)?.content ?: chat.toString()
                },
            )
        }
    } else {
        null
    }
    logger.info {
        "carbon lane: " + when {
            carbonLane == null -> "OFF (knob or no live api) — the text shapes stay"
            carbonLane.designed() -> "ON — designed cards (Chrome + Shiki) for born main-lane messages"
            else -> "ON — silicon cards (Chrome/Shiki tools missing: install-carbon.nu) for born main-lane messages"
        }
    }

    // THE QUESTIONS' throat (the answer round-trip): the commands lane's
    // OWN files — the chat the owner's taps already ride. A hanging
    // question is critical: the live-view law applies (the cooldown never
    // gates it, a 429 widens the window). Without a live api (SHADOW /
    // DRY-RUN) the board still REGISTERS — the stream's laws hold, only
    // the phone's message is missing. Declared BEFORE the client: the
    // stream callback below captures it.
    val board: QuestionBoard = commandsTelegram?.let { questionTelegram ->
        QuestionBoard(
            sendQuestion = { text, markup -> questionTelegram.ask(TgConfig.load(remote), text, markup) ?: 0L },
            // the card's own edits are CRITICAL: an advance/seal is never
            // dropped by the render throttle (the question surface's law)
            editQuestion = { mid, text, markup ->
                questionTelegram.editCritical(TgConfig.load(remote), mid, text, markup)
            },
            store = questionStore,
        )
    } ?: QuestionBoard(store = questionStore)

    // THE OPEN MENU MIRROR — declared before the client (its stream
    // callback captures the holder, the busTaps pattern): assigned right
    // after the history exists. Null (no live api) = the honest nothing —
    // the commands' own live re-read keeps working, nothing edits.
    var mirrorRefresh: MenuMirrorRefresher? = null

    // one send path for everything the channel says: the knob's leg (shadow
    // logs, dry-run composes+logs, LIVE posts with cooldown/outbox/last-ph);
    // the markup (the buttons) rides deliverMarkup — live posts it, the
    // shadow contract stays text. This is the COMMANDS lane (the main
    // throat): replies, buttons, announces — never render volume. The BORN
    // message's id comes back (null = nothing flew) — the OPEN MENU MIRROR
    // registers the /mode and /plan_model_effort menus so they can
    // self-refresh on the fork's config_option_update.
    val speakText: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
        val now = System.currentTimeMillis() / 1000.0
        send.leg.deliverMarkup(
            ShadowDecision(ts = now, tsIso = TimeIso.format(now), watcher = "channel", decision = "say", text = text),
            loud,
            markup,
        )
    }

    // THE RICH COMMANDS THROAT (24/11): the commands lane's Bot API 10.1
    // envelope. Null (shadow/dry-run, a spent window, a rejection) is the
    // honest nothing — the caller answers with its own HTML `<pre>`.
    val richText: suspend (String, Boolean, JsonObject?) -> Long? = { html, loud, markup ->
        commandsTelegram?.sendRichHtml(TgConfig.load(remote), html, loud, markup)
    }

    /**
     * THE CARBON ATTEMPT (3/12): the same message as a PNG card. Null when
     * the lane is off, the body carries nothing, or the render/upload
     * failed — every caller then speaks its text leg, so the words arrive.
     */
    val carbonSay: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
        if (carbonLane == null) {
            null
        } else {
            CarbonText.message(text)?.let { doc ->
                carbonLane.send(CarbonCard(doc, CarbonText.languageOf(doc)), loud, markup)
            }
        }
    }

    // the ONE speak path for everything the channel says: carbon first (the
    // owner's 3/12 order), the text legs as the honest fallback
    val speak: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
        carbonSay(text, loud, markup) ?: speakText(text, loud, markup)
    }

    val richSpeak: suspend (String, Boolean, JsonObject?) -> Long? = { html, loud, markup ->
        carbonSay(html, loud, markup) ?: richText(html, loud, markup)
    }

    // ONE 'say' shape per lane (2/12): the render and the important throats
    // differ in the LEG, never in the decision's built fields.
    suspend fun sayOn(
        leg: SendLeg,
        watcher: String,
        text: String,
        loud: Boolean,
        markup: JsonObject?,
        rich: Boolean = true,
    ): Long? {
        val now = System.currentTimeMillis() / 1000.0
        return leg.deliverMarkup(
            ShadowDecision(ts = now, tsIso = TimeIso.format(now), watcher = watcher, decision = "say", text = text),
            loud,
            markup,
            rich,
        )
    }

    // the RENDER lane's speak: the live view's card, feed and boxes ride the
    // firehose throat — render volume never touches the commands budget.
    // The message id comes back (the collapsed CoT blocks register it —
    // the tap's edit target); parked/null when the send didn't fly.
    val fireSpeak: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
        sayOn(send.firehose, "channel-live", text, loud, markup)
    }

    // THE CLASSIC RENDER LANE (the scroll law, 24/11): code-only bodies (the
    // tool boxes, the file viewer) ride sendMessage — the rich pre wraps
    // long lines, the classic pre scrolls. Same throat, same outbox.
    val fireSpeakPlain: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
        sayOn(send.firehose, "channel-live", text, loud, markup, rich = false)
    }

    // THE IMPORTANT THROAT (2/12, the owner's partition): the turn's record
    // and ANSWER ride the commands lane — the chat with questions,
    // notifications and management never drowns in render spam.
    val mainSpeak: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
        // the record is born once and read — it earns the card (3/12)
        carbonSay(text, loud, markup) ?: sayOn(send.leg, "channel", text, loud, markup)
    }

    val mainSpeakPlain: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
        sayOn(send.leg, "channel", text, loud, markup, rich = false)
    }

    // the client's stream callback feeds the hub directly; the resync after a
    // reconnect re-baselines the view (the lost events stay lost — no replay)
    // F17 live: a finished turn (task_complete) drains the dormant queue —
    // the texts that arrived mid-turn fire as inbounds now
    val queue = InboundQueue(File(File(cfg.homeDir, "state"), QUEUE_FILE))
    var drainQueue: suspend () -> Unit = {}
    // THE DEFAULT-MODE ENFORCEMENT (4/11): the holder pattern (drainQueue's
    // law) — the stream callback below captures it, the body binds right
    // after the client exists. Fires SetMode(yolo) once per task whose
    // snapshot carries NO meta.mode (the default IS Full access).
    var enforceDefaultMode: suspend (String) -> Unit = {}
    // THE CHILD'S OWN STREAM (12/11): the same holder pattern. A Task/Agent
    // launch ACK (the `subagentAgentId` additive field) is the fork
    // contract's own invite to subscribe the child's session topic — the
    // frames route into the parent card's child windows at the hub. The
    // body binds right after the client exists.
    var childSubscribe: suspend (parentTaskId: String, agentId: String) -> Unit = { _, _ -> }
    // THE TASK TITLES (14/11, the any-task law): a question card must say
    // WHICH conversation asked. The ANY-TASK watcher fills this map from the
    // tasks-index every tick; the stream callbacks read it (a miss is null =
    // the card renders without the context line — honest, never a guess).
    val taskTitles = java.util.concurrent.ConcurrentHashMap<String, String>()

    // U1b: the producer is assigned right after the client exists (its
    // final-answer read is a channel query) — the callback reads the holder.
    var busTaps: BusProducer? = null
    // E2: the turn tap — built ONLY when the facade measures (the busTaps
    // pattern); it counts the same frames the producer reads, never double-
    // counting the sink (whose written/failures stay the one bus truth).
    val turnTaps = if (metrics.measures) TurnMetricsTap(metrics) else null
    // THE CONNECTION'S SEQ FLOOR (14/11): one tally for everything the wire
    // delivers on THIS connection — stream events of every subscribed task
    // and every keepalive — so the gap verdict never mistakes the other
    // subscriptions' traffic for lost events (the pump serializes its
    // callbacks: no lock, one reader).
    val connSeqFloor = ConnSeqFloor()
    // M0's attach clock: armed by a subscribe, fired by the FIRST folded
    // frame of that very task (a subscription with no burst never records).
    val attachClock = AttachClock()
    // M2: the pump's effects as data — the callback OFFERS, the worker runs.
    // The mailbox is kap 5.4.0's KapProcess (the dogfooding: the bot's
    // hand-rolled StreamEffects is gone): the named strategy IS the old
    // trySend law — DropLatest keeps the buffered effects and drops the
    // INCOMING one on overflow, counted; 45 s per item; failures isolated.
    val streamEffects = KapProcess<StreamEffect>(
        name = MailboxName("stream-effects"),
        backpressure = Backpressure.DropLatest(SlotCount(STREAM_EFFECT_SLOTS)),
        itemBudget = ItemBudget(STREAM_EFFECT_BUDGET),
        observe = ::logStreamEffectEvent,
    )
    // M3: the OPEN dispatch lanes → their child agentIds (toolCallId keyed),
    // so a lane's close releases exactly its child's subscription.
    val childLanes = java.util.concurrent.ConcurrentHashMap<String, String>()
    val client = ChannelClient(
        transportFactory = { UnixSocketTransport { socketFile } },
        tokenReader = { tokenFile.takeIf { it.exists() }?.readText() },
        onStreamEvent = { frame ->
            // M0: the pump's own clock — how long this callback holds the ONE
            // reader; the stall counter is the freeze the owner feels.
            val startedAt = System.nanoTime()
            try {
                feedAndResync(hub, connSeqFloor, frame, System.currentTimeMillis())
            // ADR-019: the turn's lifecycle rides the same frames the live
            // view folds — the tap never changes what the bot says or does
            busTaps?.onFrame(frame)
            turnTaps?.onFrame(frame)
            // E3: the span tree derives from the SAME real events — one
            // owner per tap point, the channel module never sees a span
            otel?.onFrame(frame)
            // THE ANSWER ROUND-TRIP rides the EFFECT lane (M2): the board's
            // sends and seals never hold the reader — the frame still folds
            // here, the effects run in their own supervised worker.
            streamEffects.offer(StreamEffect.RegisterQuestion(frame, taskTitles[frame.taskId]))
            when ((frame.event["type"] as? JsonPrimitive)?.content) {
                // THE CHILD'S OWN STREAM (12/11): a dispatch lane's launch
                // ACK carries `subagentAgentId` — the fork contract's own
                // invite (the child session topic `sess_subagent_<id>`).
                // M3: the lane's CLOSE (status completed/failed) releases the
                // child's subscription — the remembered map only ever holds
                // live work.
                "tool_call", "tool_call_update" -> {
                    val toolId = (frame.event["toolCallId"] as? JsonPrimitive)?.content
                    val agentId = (frame.event["subagentAgentId"] as? JsonPrimitive)?.content
                    if (!agentId.isNullOrBlank()) {
                        if (toolId != null) childLanes[toolId] = agentId
                        streamEffects.offer(StreamEffect.SubscribeChild(frame.taskId, agentId))
                    }
                    val status = (frame.event["status"] as? JsonPrimitive)?.content
                    if ((status == "completed" || status == "failed") && toolId != null) {
                        childLanes.remove(toolId)?.let { closed ->
                            streamEffects.offer(StreamEffect.UnsubscribeChild(closed))
                        }
                    }
                }
                // THE SEAL LAW (measured live 31/10): task_complete does NOT
                // kill questions — a cancelled/moved-on turn leaves the
                // interaction ALIVE in the CLI broker (the owner's question
                // was answered by the app AFTER the cancel), and the
                // elicitation_response that lands when it resolves seals on
                // its own. task_error DOES kill it: the broker died with the
                // turn.
                "task_complete" -> {
                    streamEffects.offer(StreamEffect.DrainQueue)
                    // the turn's seal is the mirror's second expiry: the open
                    // menu of THIS task dies with it (the TTL is the first)
                    streamEffects.offer(StreamEffect.SealMirror(frame.taskId))
                }

                "task_error" ->
                    streamEffects.offer(
                        StreamEffect.ResolveTask(frame.taskId, "⌛ The turn ended — the question was left unanswered."),
                    )

                // THE DEFAULT-MODE ENFORCEMENT (4/11): a turn starting for a
                // watched task is the moment the default (Full access) is
                // WRITTEN when the conversation never chose one.
                // M5: NEVER for a CHILD session — the child follows its
                // parent's mode; a SetMode aimed at sess_subagent_<id> would
                // be a write to a session that has no mode of its own.
                "task_run_started" ->
                    if (!isSubagentSession(frame.taskId)) {
                        streamEffects.offer(StreamEffect.EnforceMode(frame.taskId))
                    }

                "permission_response", "elicitation_response" ->
                    (frame.event["requestId"] as? JsonPrimitive)?.content?.let {
                        streamEffects.offer(StreamEffect.ResolveRequest(it, "✅ Answered from the app."))
                    }

                // EL ESPEJO DE LOS MENUS (the fork's config_option_update,
                // additive): a config write ANYWHERE is the open menu's
                // refresh trigger. The payload is only the trigger — the
                // fresh state is re-READ live by the worker; a foreign shape
                // is IGNORED (one log line, the additive rule).
                ConfigOptionsUpdate.TYPE -> {
                    val options = ConfigOptionsUpdate.parse(frame.event)
                    if (options == null) {
                        logger.info {
                            "config_option_update ${frame.taskId.takeLast(SID_TAIL)}: foreign shape — ignored"
                        }
                    } else {
                        streamEffects.offer(StreamEffect.RefreshMenu(frame.taskId, options))
                    }
                }
            }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // cancellation is the process's own — never logged as a frame failure
            } catch (e: Exception) {
                // M0 keeps the old policy (the pump's caller restarts the session)
                // but the failure must LEAVE A TRACE — a silent throw here was
                // exactly the kind of hole the stabilization is closing.
                logger.warn(e) {
                    "stream callback FAILED on ${frame.taskId.takeLast(SID_TAIL)} — propagating " +
                        "(the session's restart policy owns the recovery)"
                }
                throw e
            } finally {
                val elapsedMs = (System.nanoTime() - startedAt) / NANOS_PER_MS
                metrics.streamCallback(elapsedMs)
                if (elapsedMs > STALL_LINE_MS) metrics.streamStall()
                attachClock.fire(frame.taskId)?.let { latencyMs -> metrics.attachFirstFrame(latencyMs) }
            }
        },
        onInboundResult = { result ->
            when {
                result.duplicate -> logger.info { "inbound ${result.id}: DUPLICATE (server dedupe) — not re-sent" }
                result.replies.isEmpty() -> logger.info { "inbound ${result.id}: accepted (no system replies)" }
                else -> result.replies.forEach { reply -> speak(reply, false, null) }
            }
        },
        onResubscribed = { taskId ->
            logger.info { "channel resync after reconnect: $taskId re-baselined (lost events stay lost)" }
            hub.resync(taskId)
            // M2: the stream never replays — re-read the already-pending
            // interactions ONCE from the snapshot (the board's dedupe makes
            // a double delivery harmless) instead of waiting for a re-ask.
            streamEffects.offer(StreamEffect.RecoverAfterReconnect(taskId))
        },
        // THE HEARTBEAT'S SEQ ACCOUNTING: the keepalive consumes the
        // connection's counter — without this every quiet stretch reads as
        // a lost-event gap and the resync wipes the accumulating CoT
        // (measured live 31/10: the blocks never reached 3000). The
        // future watchdog keys HERE: a missing heartbeat is a dead bus.
        // The floor admits EVERY keepalive's seq (any task's — they all
        // consume the shared connection counter, 14/11): a heartbeat of
        // one subscription is never a lost event of another.
        onKeepalive = { frame ->
            connSeqFloor.admit(frame.seq)
            hub.keepalive(frame.taskId, frame.seq)
        },
    )

    // M0: the subscriptions gauge — the leak's witness, read at scrape time
    // (the main view never unsubscribed the task it left; the number must
    // stay bounded by the watcher's caps, not grow with every tap).
    metrics.subscriptions { client.subscriptionCount }

    // THE DEFAULT-MODE ENFORCEMENT's body (the late bind — the callback above
    // captured the holder): the same snapshot read the /mode card uses, the
    // guard set dies with the process so the fork's truth is re-checked after
    // every restart (an owner-chosen mode is never stomped: it IS in meta.mode).
    // The guard's invariant (the audit's pin): PUMP-OWNED, PROCESS-LIFETIME —
    // the pump's stream callback is its only writer and nothing clears it.
    val yoloGuard = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    enforceDefaultMode = { taskId ->
        enforceDefaultModeOnRunStart(
            taskId,
            guard = yoloGuard,
            query = { q -> client.query(q) },
            workspaceOf = { sid -> workspacePathOf(cfg.baseDir, sid) },
            log = { message -> logger.info { message } },
        )
    }

    // THE CHILD'S SUBSCRIPTIONS' body (12/11 — the holder's late bind):
    // once per (parent, child); the child rides the PARENT's remembered
    // workspace (the same map the reconnect replays), the default
    // workspace is the honest fallback. `client.subscribe` dedupes the
    // map, the seen-set dedupes the frames.
    val childSubsSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    val defaultWs = File(File(cfg.baseDir, "workspace"), "default").absolutePath
    childSubscribe = { parent, agentId ->
        if (childSubsSeen.add("$parent/$agentId")) {
            val ws = client.subscriptionWs(parent) ?: defaultWs
            client.subscribe(subagentSessionId(agentId), ws)
            logger.info {
                "child stream subscribed: ${subagentSessionId(agentId).takeLast(SID_TAIL)} " +
                    "(parent ...${parent.takeLast(SID_TAIL)})"
            }
        }
    }

    // U1b — the bus producer (ADR-019): OFF by default (the knob is read at
    // boot in Main; OFF means this block does not run, not even a file stat).
    // The final answer is the SAME snapshot read the live view speaks at the
    // seal: the daemon DOES see the assistant's text — nothing is invented.
    if (eventBusOn) {
        val sink = BusSink(
            File(File(cfg.baseDir, "agent-brain"), BUS_FILE),
            log = { message -> logger.warn { message } },
        )
        // E2: the sink's own counters ARE the bus truth — the gauges read
        // them at scrape time, no second count anywhere
        metrics.busGauges(written = { sink.written }, failures = { sink.failures })
        busTaps = BusProducer(
            sink = sink,
            finalTurn = { taskId ->
                finalTurnOf(
                    taskId,
                    query = { q -> client.query(q) },
                    workspaceOf = { sid -> workspacePathOf(cfg.baseDir, sid) },
                    log = { message -> logger.warn { message } },
                )
            },
            // the per-turn cost ledger's model: the same selection the /plan
            // card reads, asked once per sealed turn (null = unpriced, honest)
            modelOf = { taskId ->
                modelInForceOf(
                    taskId,
                    query = { q -> client.query(q) },
                    workspaceOf = { sid -> workspacePathOf(cfg.baseDir, sid) },
                    log = { message -> logger.warn { message } },
                )
            },
            log = { message -> logger.warn { message } },
        )
        logger.info { "event_bus ON — appending to ${File(File(cfg.baseDir, "agent-brain"), BUS_FILE)}" }
    }
    // U2 — /brain + /memory: agent-brain's localhost HTTP (no auth). The
    // endpoint is `brain_url` in the same daemon.json (read once; absent =
    // agent-brain's own 8765). The commands render the reading list; the
    // transport lives here, never in the channel module.
    val brainEndpoint = BrainEndpoint.load(File(cfg.homeDir, SendKnob.FILE_NAME))
    if (brainEndpoint.warning != null) logger.warn { "brain endpoint: ${brainEndpoint.warning}" }
    val gateway = brainGateway(brainEndpoint, metrics = metrics)
    val brain = BrainCommands(gateway)
    logger.info { "brain commands wired: ${brainEndpoint.url}" }

    // memory_inject RETIRED (ADR-020 superseded): prepending the brain blob to the
    // prompt text polluted transcripts and session titles, and the CLI's own
    // UserPromptSubmit hook already carries the memory into every session the right
    // way — as model-only hook context, invisible to titles and to the transcript.
    // The knob key in daemon.json stays inert; the memory is always there, unbothering.
    logger.info { "memory_inject retired — memory rides the CLI UserPromptSubmit hook" }
    val promptTap = PromptTap(busTaps, { activePromptContext(client) })

    // 🔔 THE OWNER'S KEY-MOMENT NOTIFICATIONS — one guarded block, the
    // merge stays a one-line conflict at worst. The subagent watcher rides
    // the stack as its own Process; the seal tap rides the live view's OWN
    // seal (the facts the card already computed — nothing re-queried).
    // OFF = both null and the daemon is byte-for-byte the pre-feature one.
    // the notices are born once and read — they ride the painted leg (3/12);
    // a failed render falls back to the SAME decision as text
    val noticeLeg: SendLeg = carbonLane?.let { lane -> CarbonLeg(send.leg, lane) } ?: send.leg
    val notifs = NotificationsWire.build(cfg, send.copy(leg = noticeLeg), notificationsOn)

    // 🧭 THE ANY-TASK WATCHER (14/11): the owner's order — every input
    // zcode needs reaches his phone, even when he is NOT in the selected
    // task. A SECOND channel connection follows the tasks the index names
    // as live (plus the ones with a card still pending) and hands their
    // questions to the SAME board; foreign traffic never touches the live
    // card's hub — that isolation is the whole point of the separate
    // client. LIVE-only: without a send there is no card to deliver.
    val interventions: Interventions? = if (lanes.api != null) {
        val watchClient = ChannelClient(
            transportFactory = { UnixSocketTransport { socketFile } },
            tokenReader = { tokenFile.takeIf { it.exists() }?.readText() },
            onStreamEvent = { frame ->
                // The same round-trip the main callback runs, minus the
                // hub: the watch connection exists FOR the questions.
                when ((frame.event["type"] as? JsonPrimitive)?.content) {
                    "task_error" ->
                        board.resolveTask(frame.taskId, "⌛ The turn ended — the question was left unanswered.")

                    "permission_response", "elicitation_response" ->
                        (frame.event["requestId"] as? JsonPrimitive)?.content?.let {
                            board.resolveByRequestId(it, "✅ Answered from the app.")
                        }

                    else -> board.onStreamEvent(frame, taskTitles[frame.taskId])
                }
            },
        )
        val ops = object : WatchOps {
            override suspend fun subscribe(taskId: String, workspacePath: String) {
                watchClient.subscribe(taskId, workspacePath)
            }

            override suspend fun unsubscribe(taskId: String) {
                watchClient.unsubscribe(taskId)
            }

            override suspend fun snapshot(taskId: String, workspacePath: String): String? {
                val query = ChannelQuery.TaskSnapshot(taskId, workspacePath, messageLimit = 1)
                return when (val answer = watchClient.query(query)) {
                    is QueryAnswer.Ok -> answer.resultJson
                    else -> null
                }
            }
        }
        Interventions(
            client = watchClient,
            notifs = InterventionsNotifs(cfg.baseDir, board, ops, taskTitles),
        )
    } else {
        null
    }

    drainQueue = {
        val pending = queue.drain()
        if (pending.isNotEmpty()) {
            delay(QUEUE_DRAIN_DELAY) // let the session's phase settle before the next prompt
            pending.forEachIndexed { i, p ->
                val token = promptTap.begin(p.text)
                val outbound = promptTap.prepare(p.text)
                val fired = client.sendInbound(outbound, "${p.messageId}-q$i", System.currentTimeMillis())
                if (fired == InboundReceipt.FIRED) promptTap.fired(token) else promptTap.dropped(token)
                logger.info {
                    "queue drained: ${p.messageId} (…) ${if (fired == InboundReceipt.FIRED) "fired" else "FAILED"}"
                }
            }
        }
    }

    // the history reader, built ONCE (the queue's pattern): both consumers
    // share it — the poller's commands AND the live view's title resolution
    val history: TasksHistory = TasksHistoryIo(cfg.baseDir)

    // THE MIRROR'S THROAT (the board's exact pattern): the commands lane's
    // api + the SHARED cooldown file — a throttled edit skips itself, never
    // retry-spams. The reads ride the channel client (the SAME queries the
    // commands use: the one-message taskSnapshot for the mode, the
    // modelSelection for the plan). The edit answers false when nothing
    // flew; the refresher folds that honestly (the baseline does not move).
    // The draft's source binds AFTER the commands exist (buildPoller below).
    if (lanes.api != null) {
        val mirrorTelegram = LiveTelegram(
            api = lanes.api,
            cooldown = Cooldown(readFile = { File(pythonState, LaneFiles.COOLDOWN).takeIf { it.exists() } }),
        )
        // A failed title lookup degrades the mirror text to the bare menu —
        // the swallowed exception IS the honest degrade, not a lost cause.
        @Suppress("SwallowedException")
        suspend fun titleOrNull(taskId: String): String? = try {
            history.ctxTasks(BotCommands.SCOPE_FOR_PICK).firstOrNull { r -> r.sid == taskId }?.title
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        mirrorRefresh = MenuMirrorRefresher.create(
            readMode = { taskId, ws ->
                (client.query(ChannelQuery.TaskSnapshot(taskId, ws, messageLimit = 1)) as? QueryAnswer.Ok)
                    ?.let { ModeMenu.currentFrom(it.resultJson) }
            },
            titleOf = { taskId -> titleOrNull(taskId)?.takeIf { it.isNotEmpty() } },
            edit = { _, messageId, text, markup ->
                // the mirror's chat IS the bot's own chat (cfg.chatId — the
                // recorded chatId is the registry's data; this throat has one)
                mirrorTelegram.edit(TgConfig.load(remote), messageId, text, markup)
            },
        )
    }

    // B6 — /deploy: the pure machine + THE DOOR's flow, built ONCE (the
    // arm outlives the updates that touch it). The announce rides the
    // commands lane's leg and its message id is the door's receipt: no
    // announce, no spawn. The spawn is the REAL edge — its OWN one-shot
    // launchd job (measured 2/11 22:02: nohup+ProcessBuilder DIED at the
    // script's own bootout of this daemon; a sibling job survives it).
    // 2026-11-04: a SECOND edge for the fork deploy — its own label, its
    // own log, its own plist; a BOTH deploy spawns fork FIRST because a
    // sibling job survives the daemon deploy's own bootout.
    val deployLog = File(File(cfg.homeDir, "logs"), DeploySpawn.LOG_FILE_NAME)
    val deployEdge = DeploySpawn(
        script = DeployScriptKnob.load(File(cfg.homeDir, SendKnob.FILE_NAME)),
        logFile = deployLog,
        plistFile = File(File(cfg.homeDir, "state"), DeploySpawn.JOB_PLIST_NAME),
    )
    val forkDeployLog = File(File(cfg.homeDir, "logs"), DeploySpawn.FORK_LOG_FILE_NAME)
    val forkDeployEdge = DeploySpawn(
        script = DeployScriptKnob.loadFork(File(cfg.homeDir, SendKnob.FILE_NAME)),
        logFile = forkDeployLog,
        plistFile = File(File(cfg.homeDir, "state"), DeploySpawn.FORK_JOB_PLIST_NAME),
        // THE MIRROR (4/11), now under the ONE-TAP law: the fork button runs
        // the SAME script+args as the shell's `zcode-deploy` — build-install
        // --quit (build-install is REAL by design; the old script's
        // --real/dryrun concern died with it). The build speaks its phases to
        // Telegram and the arc is FULLY automatic: build with the app alive,
        // then the script closes ZCode itself (the owner: «a separate Ghostty
        // should be able to close zcode without needing command q» [translated]), swaps and
        // reopens — seconds of channel down at the very end.
        args = listOf("--quit"),
        label = DeploySpawn.FORK_JOB_LABEL,
    )
    // THE WHATSDIGEST EDGE (10/11, the 📱 target): the sibling ecosystem's
    // own canonical deploy script — build with tests, install, its LaunchAgent
    // restarts the whatsdigest daemon and the script verifies itself. A
    // sibling job of everything: THIS daemon is never at stake.
    val whatsappDeployLog = File(File(cfg.homeDir, "logs"), DeploySpawn.WHATSAPP_LOG_FILE_NAME)
    val whatsappDeployEdge = DeploySpawn(
        script = DeployScriptKnob.loadWhatsapp(File(cfg.homeDir, SendKnob.FILE_NAME)),
        logFile = whatsappDeployLog,
        plistFile = File(File(cfg.homeDir, "state"), DeploySpawn.WHATSAPP_JOB_PLIST_NAME),
        label = DeploySpawn.WHATSAPP_JOB_LABEL,
    )
    // THE BRAIN EDGE (15/11, the 🧠 target): agent-brain's own canonical
    // deploy (installDist + detekt → its LaunchAgent restart → /ready), the
    // same script deploy-all's 2/4 leg runs. A sibling job of
    // everything: the brief memory/RAG outage degrades honestly, THIS daemon
    // is never at stake.
    val brainDeployLog = File(File(cfg.homeDir, "logs"), DeploySpawn.BRAIN_LOG_FILE_NAME)
    val brainDeployEdge = DeploySpawn(
        script = DeployScriptKnob.loadBrain(File(cfg.homeDir, SendKnob.FILE_NAME)),
        logFile = brainDeployLog,
        plistFile = File(File(cfg.homeDir, "state"), DeploySpawn.BRAIN_JOB_PLIST_NAME),
        label = DeploySpawn.BRAIN_JOB_LABEL,
    )
    // THE ROW-DIE EDIT (4/11, the one-tap law): when a target fires, the
    // targets card's button row dies IN PLACE — the mirror's exact edit
    // throat (LiveTelegram.edit over the shared cooldown file, the bot's
    // own chat). Null api (SHADOW / DRY-RUN) = the closure answers false
    // (the edit never flies): the row stays as decoration and the flow's
    // in-flight refusal answers its taps (best-effort either way).
    // THE 📸 DOOR (the owner, 25/11): the button carries only an id; the
    // registry holds the text and silicon draws the image ONLY on the tap —
    // the phone never gets a photo nobody asked for (the account's risk is
    // the stream, not the request). No api (SHADOW/DRY-RUN) = the door off.
    val pngShots = PngShots()
    // THE /gitdiff REGISTRY: the list's file buttons carry `gd:<id>:<view>`
    // and this table remembers the workspace, base and change each id names.
    val gitMenu = GitDiffMenu()
    val pngTaps = lanes.api?.let { api ->
        PngTaps(
            shots = pngShots,
            upload = { fields, file ->
                api.upload("sendPhoto", fields, "photo", file)
                Unit
            },
            // a paged body flies as ONE album (the owner, 25/11): every page
            // stays under Telegram's 2560-px photo cap, so the zoom is sharp
            uploadAlbum = { fields, files ->
                api.uploadAlbum("sendMediaGroup", fields, files)
                Unit
            },
            chatId = {
                val chat = TgConfig.load(remote).chatId
                (chat as? JsonPrimitive)?.content ?: chat.toString()
            },
            tmpDir = File(cfg.homeDir, "state"),
            // THE UNIFIED DIFF'S CARD (the owner, 4/12): the same designed
            // press the born messages ride; null = the mono fallback
            html = htmlPress,
        )
    }
    val deployTelegram = lanes.api?.let { api ->
        LiveTelegram(
            api = api,
            cooldown = Cooldown(readFile = { File(pythonState, LaneFiles.COOLDOWN).takeIf { it.exists() } }),
        )
    }
    val deployEdit: suspend (Long, String, JsonObject?) -> Boolean = { messageId, text, markup ->
        // RICH FIRST (24/11): the targets card is born rich (its table body),
        // so the row-die edits the SAME message's rich shape; the classic
        // edit stays the fallback for cards born before the switch.
        val cfg = TgConfig.load(remote)
        (deployTelegram?.editRichHtml(cfg, messageId, text, markup, critical = true) ?: false) ||
            (deployTelegram?.edit(cfg, messageId, text, markup) ?: false)
    }
    // THE SAY LADDER: the commands lane's leg; `rich=false` is the plain
    // body's own path (a table body would be rejected by sendMessage).
    val deploySay: suspend (String, Boolean, JsonObject?, Boolean) -> Long? = { text, loud, markup, rich ->
        val now = System.currentTimeMillis() / 1000.0
        send.leg.deliverMarkup(
            ShadowDecision(
                ts = now,
                tsIso = TimeIso.format(now),
                watcher = "channel",
                decision = "say",
                text = text,
            ),
            loud,
            markup,
            rich,
        )
    }
    val deployFlow = DeployFlow(
        machine = DeployCommand(),
        say = { text, loud, markup -> deploySay(text, loud, markup, true) },
        // THE DEPLOY CARD STAYS TEXT (3/12): it streams progress by EDITING
        // its own message in place (the target rows die as they fire), and a
        // photo cannot be re-painted — the carbon lane never sees it.
        sayPair = { rich, plain, loud, markup ->
            richText(rich, loud, markup) ?: deploySay(plain, loud, markup, false)
        },
        spawn = { target ->
            // BOTH never arrives here: the FLOW splits it (fork first — the
            // survival order is the flow's law, pinned by its test). This
            // edge only maps ATOMIC targets to their own sibling job.
            when (target) {
                DeployCommand.Target.BOT -> {
                    deployEdge.spawn()
                    logger.warn {
                        "deploy(bot): ${DeploySpawn.JOB_LABEL} bootstrapped as its OWN job " +
                            "(survives this daemon's bootout) — log: $deployLog"
                    }
                }
                DeployCommand.Target.FORK -> {
                    forkDeployEdge.spawn()
                    logger.warn {
                        "deploy(fork): ${DeploySpawn.FORK_JOB_LABEL} bootstrapped as its OWN job " +
                            "(sibling of the daemon; this daemon SURVIVES it) — log: $forkDeployLog"
                    }
                }
                DeployCommand.Target.WHATSAPP -> {
                    whatsappDeployEdge.spawn()
                    logger.warn {
                        "deploy(whatsapp): ${DeploySpawn.WHATSAPP_JOB_LABEL} bootstrapped as its OWN job " +
                            "(sibling of everything; this daemon is never at stake) — log: $whatsappDeployLog"
                    }
                }
                DeployCommand.Target.BRAIN -> {
                    brainDeployEdge.spawn()
                    logger.warn {
                        "deploy(brain): ${DeploySpawn.BRAIN_JOB_LABEL} bootstrapped as its OWN job " +
                            "(sibling of everything; this daemon is never at stake) — log: $brainDeployLog"
                    }
                }
                DeployCommand.Target.ALL -> throw IllegalStateException(
                    "deploy(ALL) must be split by the flow (fork first) — the wiring only spawns atomic targets",
                )
            }
        },
        // THE DURABLE JOB STATE (3/12): the flow's 20-min slot is a fast
        // path; the launchd job is the truth. ALL = any leg still running
        // (its wave clears them anyway).
        busy = { target ->
            when (target) {
                DeployCommand.Target.BOT -> deployEdge.busy()
                DeployCommand.Target.FORK -> forkDeployEdge.busy()
                DeployCommand.Target.WHATSAPP -> whatsappDeployEdge.busy()
                DeployCommand.Target.BRAIN -> brainDeployEdge.busy()
                DeployCommand.Target.ALL ->
                    listOf(forkDeployEdge, brainDeployEdge, deployEdge, whatsappDeployEdge).any { it.busy() }
            }
        },
        // THE PRE-WAVE KILL (3/12, the owner: deploy-all clears on its own):
        // the SAME hub script the phone and the terminal run — ONE kill
        // implementation, never a second bootout ladder. False = it could
        // not clear every label; the spawn guard still decides.
        clearInFlight = {
            val stopScript = File(System.getProperty("user.home"), "Scripts/scripts/deploy-stop.nu")
            when (
                val run = NuScriptRunner.run(
                    stopScript.absolutePath,
                    emptyList(),
                    File(File(cfg.homeDir, "logs"), "fleet-deploy-stop.log"),
                )
            ) {
                is NuScriptRunner.Run.Ran -> run.exit == 0
                NuScriptRunner.Run.TimedOut -> false
                is NuScriptRunner.Run.Errored -> false
            }
        },
        edit = deployEdit,
        ownerUserId = { TgConfig.load(remote).ownerUserId },
    )

    // the /verbosity level's store, built ONCE, SHARED: the commands WRITE
    // it, the publisher READS it per tick — one instance, one truth (the
    // file-backed store: the owner's choice survives the restarts)
    val verbosity: VerbositySetting = FileVerbositySetting(File(File(cfg.homeDir, "state"), VERBOSITY_FILE))

    // Python's F22: /retry's ammo — the LAST FIRED prompt, one JSON in the
    // daemon's OWN state dir (the queue's and the verbosity store's exact
    // pattern: ~/.zcode/bot-kotlin/state, one file, one law)
    val lastPrompt = LastPrompt(File(File(cfg.homeDir, "state"), LAST_PROMPT_FILE))


    // THE FILE VIEWER (the owner, 5/11): one menu, two doors — the
    // publisher attaches «📄 full file» to write/edit closes, the
    // commands answer its taps. The read is FRESH AT TAP TIME (his
    // choice), capped honestly at 2 MB (a phone viewer's ceiling, the
    // cap SPEAKS inside the content — never a silent truncation).
    val fileMenu: FileMenu? = lanes.live?.let { lane ->
        val viewerTelegram = LiveTelegram(api = lane.api, cooldown = lane.cooldown, lastPh = lane.lastPh)
        FileMenu(
            read = { path ->
                runCatching {
                    val file = java.io.File(path)
                    when {
                        !file.isFile -> null
                        file.length() > FILE_VIEWER_MAX_BYTES ->
                            "(file of ${file.length() / 1_000_000} MB — truncated to the first 2 MB)\n" +
                                file.readText().take(FILE_VIEWER_MAX_BYTES.toInt())

                        else -> file.readText()
                    }
                }.getOrNull()
            },
            // the viewer is CODE: classic send + classic edits (scroll law)
            edit = { mid, text, markup -> viewerTelegram.editPlain(lane.config(), mid, text, markup) },
            send = { text, markup -> fireSpeakPlain(text, false, markup) },
        )
    }
    // THE VIOLET VOICE's knob (5/11): rich_voice in daemon.json, ON by
    // default (his explicit order makes ON safe) — OFF is the pre-feature
    // voice, byte for byte
    val richVoice = OnOffKnob.load(File(cfg.homeDir, SendKnob.FILE_NAME), OnOffKnob.RICH_VOICE).on
    if (!richVoice) logger.warn { "rich_voice knob: OFF — the LLM's voice rides plain texts" }

    val liveView = buildLiveView(
        send,
        lanes,
        hub,
        client,
        fireSpeak,
        File(File(cfg.homeDir, "state"), LIVE_ORPHAN_FILE),
        history,
        verbosity,
        workspaceOf = { sid -> workspacePathOf(cfg.baseDir, sid) },
        onSeal = notifs?.onSeal ?: NotificationsWire.noSeal,
        richVoice = richVoice,
        speakPlain = { text, markup -> fireSpeakPlain(text, false, markup) },
        speakImportant = { text, markup -> mainSpeak(text, false, markup) },
        speakImportantPlain = { text, markup -> mainSpeakPlain(text, false, markup) },
        // THE CARBON DIGEST (3/12): the turn's voice as ONE well-formed card;
        // null (knob off, render/upload failed) keeps the HTML pages below.
        speakCarbon = { doc, markup ->
            carbonLane?.send(CarbonCard(doc, CarbonText.languageOf(doc)), loud = false, markup)
        },
        pngShots = pngShots,
        pngShotOf = { lane -> ToolBox.pngShot(lane) },
    )
    val wired = buildPoller(
        cfg,
        lanes.api,
        pythonState,
        pollOn,
        hub,
        client,
        speak,
        richSpeak,
        remote,
        queue,
        history,
        verbosity,
        deployFlow = deployFlow,
        lastPrompt = lastPrompt,
        // THE BOARD'S OWN THROAT: the wired board SENT the cards — the taps
        // must consult THE SAME instance. This argument was lost in the
        // 10afea7/376e564 merge and every tap hit the default-EMPTY board:
        // 100% of question taps answered «no longer pending» (measured
        // 4/11 all day — my AskUserQuestions and the plan approvals ride
        // these very cards)
        board = board,
        liveView = liveView,
        promptTap = promptTap,
        // THE 👍/👎 TAP (audit: the first preference data): the producer
        // resolves the turn it sealed on that sid and appends turn.feedback.
        onFeedback = { sid, signal -> busTaps?.feedback(sid, signal) },
        // U8'S CORRECTION TAP: steer/stop/cancel name the owner's words and
        // the live-or-sealed turn — the producer resolves the attribution.
        onCorrection = { sid, kind, text -> busTaps?.correction(sid, kind, text) },
        brain = brain,
        metrics = metrics,
        attachClock = attachClock,
        mirror = mirrorRefresh,
        fileTaps = fileMenu,
        pngTaps = pngTaps,
        // THE /gitdiff DOORS: the file rows' registry and the 📸 registry
        // their taps render into (a file tap ends as a photo).
        pngShots = pngShots,
        gitMenu = gitMenu,
        // THE AUTH SENTINEL's marker (12/11): the owner's «already attended»
        // on a Mac password dialog — one file in the daemon's OWN state dir
        // (the queue's exact pattern), pid keyed, consumed by the sentinel
        authDismiss = { pid ->
            File(File(cfg.homeDir, "state"), AUTH_DISMISSED_FILE).writeText(pid)
        },
        // M1: every dispatched command lands in the palette's ledger (the
        // refresher re-registers only when the resulting order moves).
        onCommand = palette::record,
        // the mirrored menus keep the raw legs; everything else is carbon
        speakText = speakText,
        richText = richText,
    )

    // M2: the worker's interpreter — the ONLY runner of the pump's effects.
    // Everything it calls may take time (Telegram sends, channel queries,
    // the one-second drain); NONE of it touches the reader anymore.
    val runStreamEffect: suspend (StreamEffect) -> Unit = { effect ->
        when (effect) {
            is StreamEffect.EnforceMode -> enforceDefaultMode(effect.taskId)
            is StreamEffect.RefreshMenu -> mirrorRefresh?.onConfigUpdate(effect.taskId, effect.options)
            is StreamEffect.RegisterQuestion -> board.onStreamEvent(effect.frame, effect.title)
            is StreamEffect.ResolveTask -> board.resolveTask(effect.taskId, effect.note)
            is StreamEffect.ResolveRequest -> board.resolveByRequestId(effect.requestId, effect.note)
            is StreamEffect.SealMirror -> mirrorRefresh?.seal(effect.taskId)
            StreamEffect.DrainQueue -> drainQueue()
            is StreamEffect.SubscribeChild -> childSubscribe(effect.parentTaskId, effect.agentId)
            is StreamEffect.UnsubscribeChild -> client.unsubscribe(subagentSessionId(effect.agentId))
            is StreamEffect.RecoverAfterReconnect ->
                recoverAfterReconnect(client, board, taskTitles, effect.taskId)
        }
    }
    // THE BOOT RE-ATTACH (the mirror-blind wedge's missing half): the SAME
    // bounded wait the ladder uses, then the pure decision — the bot's own
    // conversation re-subscribed ONLY while its turn is airing (the fork's
    // burst re-states the content, so the normal birth path hands the phone
    // its card back; an idle conversation earns nothing). AND the pending
    // questions' survival: EVERY airing conversation re-reads its snapshot,
    // so a question asked while the daemon was down reaches the phone (the
    // board's requestId dedupe keeps ONE card when the store already knew it).
    val bootReattach: suspend () -> Unit = {
        val up = awaitChannelUp(client::connected)
        when {
            !up -> logger.info {
                "boot re-attach skipped — the channel never came up in ${BOOT_LADDER_WAIT_MS}ms"
            }

            else -> {
                val statusJson = (client.query(ChannelQuery.BotStatus) as? QueryAnswer.Ok)?.resultJson
                val active = activeConversationOf(statusJson)
                val runningJson = active
                    ?.let { client.query(ChannelQuery.ActiveTaskIds(it.workspacePath)) as? QueryAnswer.Ok }
                    ?.resultJson
                val recovery = bootRecoveryOf(statusJson, runningJson)
                // 1) THE CARD: the bot's own conversation, only while airing.
                recovery.own?.let { own ->
                    hub.watchTask()
                    hub.watchTaskId(own.taskId, System.currentTimeMillis())
                    hub.requestTick()
                    logger.info {
                        "boot re-attach: ${own.taskId.takeLast(SID_TAIL)} was AIRING — " +
                            "subscribed again, the card re-births"
                    }
                }
                // 2) THE PENDING QUESTIONS: EVERY airing conversation re-subscribes
                //    and re-reads its own snapshot, so a question asked while the
                //    daemon was down re-announces into a card (the board's dedupe
                //    keeps one card when the store already knew it).
                val ws = active?.workspacePath
                if (ws != null) {
                    recovery.airing.forEach { sid ->
                        client.subscribe(sid, ws)
                        recoverAfterReconnect(client, board, taskTitles, sid)
                    }
                }
                if (recovery.airing.isEmpty()) {
                    logger.info { "boot recovery: no turn airing — nothing to re-attach or re-announce" }
                } else {
                    logger.info {
                        "boot recovery: ${recovery.airing.size} airing conversation(s) re-subscribed — " +
                            "pending questions re-announced"
                    }
                }
            }
        }
    }
    // THE FIREHOSE BOT'S OWN INTAKE (2/12): its messages carry the tappable
    // buttons (📸 PNG, CoT expand, box fold, card lanes) — a callback_query
    // belongs to the bot that SENT the message, so without this pump every
    // render button is dead. CALLBACK-ONLY: the owner's words and commands
    // stay on the commands bot (the partition), and the SAME commands
    // instance keeps one registry and one owner gate.
    val firePoller: Poller? = wired?.commands?.let { commands ->
        if (!TgConfig.load(remote).firehoseSplit) return@let null
        val fireApi = lanes.live?.api ?: return@let null
        Poller(
            api = fireApi,
            offsetFile = File(pythonState, "tg-offset-firehose"),
            dispatch = { cfg, update ->
                when (update) {
                    is InboundUpdate.Callback -> {
                        answerCallback(fireApi, update.callbackId)
                        commands.onCallback(update.data, update.updateId, update.fromId)
                            ?.let { reply -> speakReply(null, cfg.chatId, reply, fireSpeak, fireSpeakPlain) }
                    }

                    is InboundUpdate.Message -> logger.info {
                        "firehose bot: text ignored — commands live on the main bot (render lane is button-only)"
                    }

                    is InboundUpdate.Attachment -> logger.info { "firehose bot: attachment ignored" }
                }
            },
        )
    }
    return ChannelStack(
        client,
        liveView,
        wired?.poller,
        firePoller,
        hub,
        busTaps,
        notifs,
        wired?.bootLadder ?: {},
        interventions,
        palette,
        streamEffects,
        runStreamEffect,
        quotaWatch = wired?.quotaWatch,
        bootReattach = bootReattach,
        spineShadow = shadowFlow,
        carbonLeg = noticeLeg,
    )
}

/**
 * M2's reconnect recovery: the stream never replays, so the ALREADY-pending
 * interactions are re-read once from the snapshot and handed to the same
 * board — the very shapes the stream would deliver (dedupe by requestId
 * makes a double delivery harmless). A dead channel or a torn answer is
 * silence: the live stream still owns the next ask.
 */
private suspend fun recoverAfterReconnect(
    client: ChannelClient,
    board: QuestionBoard,
    titles: Map<String, String>,
    taskId: String,
) {
    val workspacePath = client.subscriptionWs(taskId) ?: return
    val answer = Kap {
        client.query(ChannelQuery.TaskSnapshot(taskId, workspacePath, messageLimit = 1))
    }.timeout(Timeout(SNAPSHOT_BUDGET), null).evalGraph()
    val resultJson = (answer as? QueryAnswer.Ok)?.resultJson ?: return
    InterventionsWatch.pendingQuestionEvents(resultJson).forEach { event ->
        val frame = ServerFrame.StreamEvent(
            taskId = taskId,
            seq = 0,
            at = System.currentTimeMillis(),
            event = event,
        )
        board.onStreamEvent(frame, titles[taskId])
    }
}

private const val QUEUE_FILE = "inbound-queue.json"
private const val ATTACHMENTS_DIR = "attachments"
private const val LIVE_ORPHAN_FILE = "live-view-active.json"

/** The auth sentinel's dismissal marker (state dir, pid keyed — the sentinel consumes it). */
private const val AUTH_DISMISSED_FILE = "auth-dismissed"

/** The boot default ladder's bounded channel wait: a spaced poll, never a busy wait. */
internal const val BOOT_LADDER_WAIT_MS = 30_000L
internal const val BOOT_LADDER_POLL_MS = 2_000L

/**
 * THE BOOT GATE: the channel's [BOOT_LADDER_WAIT_MS] to come up, checked every
 * [BOOT_LADDER_POLL_MS]. The wait is BOUNDED BY ITS OWN STEP COUNT — the
 * deadline IS the mechanism (the client exposes no connection flow to await,
 * so the spaced poll is the honest gate and the pause is the schedule's own).
 */
private suspend fun awaitChannelUp(connected: () -> Boolean): Boolean {
    val steps = (BOOT_LADDER_WAIT_MS / BOOT_LADDER_POLL_MS).toInt()
    // converge is the lawful bounded poll: the step count IS the deadline.
    // The state carries (checks, verdict): converge returns its own state type.
    return converge(0 to false) { (checked, _) ->
        when {
            connected() -> Convergence.Stop(checked to true)
            checked >= steps -> Convergence.Stop(checked to false)
            else -> {
                delay(BOOT_LADDER_POLL_MS)
                Convergence.Next((checked + 1) to false)
            }
        }
    }.second
}

/** ADR-019's append-only file (agent-brain's FileTailer owns the read side). */
private const val BUS_FILE = "bus-events.jsonl"

/** The /verbosity level's persisted line (FileVerbositySetting's file). */
private const val VERBOSITY_FILE = "verbosity.txt"

/** /retry's ammo (Python's F22) — the last FIRED prompt's own file (LastPrompt). */
private const val LAST_PROMPT_FILE = "last-prompt.json"

/** The question board's persisted registry (the restart's memory, FileQuestionBoardStore's file). */
private const val QUESTION_BOARD_FILE = "question-board.json"

/** The file viewer's honest ceiling — the cap speaks inside the content. */
private const val FILE_VIEWER_MAX_BYTES = 2_000_000L
private val QUEUE_DRAIN_DELAY = 1.seconds

/**
 * The never-silence view — LIVE-only (its birth message is a send), on
 * the RENDER lane. [orphanFile] is the boot-time ORPHAN SEAL's pointer
 * (the publisher's first tick edits a frozen pre-restart status message
 * once and dies — a restart never leaves a lying "thinking..." behind).
 * [history] is the REAL TITLE's source: the stream's
 * session_info_update title never arrives for some sessions and the
 * card wore the sid's tail — the resolution window is the SAME constant
 * the commands resolve picks against (no drift).
 */
private fun buildLiveView(
    send: DaemonSend,
    lanes: SendLanes,
    hub: LiveHub,
    client: ChannelClient,
    fireSpeak: suspend (String, Boolean, JsonObject?) -> Long?,
    orphanFile: File,
    history: TasksHistory,
    verbosity: VerbositySetting,
    workspaceOf: suspend (String) -> String?,
    /** 🔔 the seal tap — the notifications' hook on the card's own seal. */
    onSeal: suspend (SealFacts) -> Unit = NotificationsWire.noSeal,
    /** The violet voice (5/11) — rich messages for the LLM's prose. */
    richVoice: Boolean = true,
    /** The CLASSIC throat (24/11) — code boxes ride sendMessage so long lines scroll. */
    speakPlain: suspend (String, JsonObject?) -> Long? = { text, markup -> fireSpeak(text, false, markup) },
    /** THE IMPORTANT THROAT (2/12): the seal's record/answer ride the commands lane. */
    speakImportant: suspend (String, JsonObject?) -> Long? = { text, markup -> fireSpeak(text, false, markup) },
    speakImportantPlain: suspend (String, JsonObject?) -> Long? = speakPlain,
    /** THE CARBON DIGEST (3/12) — the voice as one PNG card; null = the HTML pages. */
    speakCarbon: suspend (CarbonDoc, JsonObject?) -> Long? = { _, _ -> null },
    /** THE 📸 DOOR (25/11) — the registry the buttons' ids point at; null = off. */
    pngShots: PngShots? = null,
    /** THE 📸 RECIPE for the non-box closes — the spectator's ToolBox owns the material. */
    pngShotOf: (ToolLive) -> PngRender.Shot? = { null },
): LivePublisher? {
    val lane = lanes.live
    if (lane == null || !send.ownsSpectator) return null
    val telegram = LiveTelegram(
        api = lane.api,
        cooldown = lane.cooldown,
        lastPh = lane.lastPh,
    )
    return LivePublisher(
        hub = hub,
        telegram = telegram,
        config = lane.config,
        channelAlive = { client.connected }, // 💓 vs 📡 in the status line: "channel healthy" vs "channel dead"
        resubscribe = { taskId ->
            // the stream watchdog's tooth: the fork's continuous bus dies
            // mid-run (measured 30/10 twice) — re-issue the subscription with
            // the bot conversation's CURRENT workspace
            val ws = when (val answer = client.query(ChannelQuery.BotStatus)) {
                is QueryAnswer.Ok ->
                    ((Json.parseToJsonElement(answer.resultJson) as? JsonObject)
                        ?.get("context") as? JsonObject)
                        ?.get("workspacePath")?.let { it as? JsonPrimitive }?.content
                else -> null
            }
            if (ws != null) client.subscribe(taskId, ws)
        },
        speak = { text, markup -> fireSpeak(text, false, markup) },
        speakPlain = speakPlain,
        speakImportant = speakImportant,
        speakImportantPlain = speakImportantPlain,
        speakCarbon = speakCarbon,
        // the transcript feed's per-tool CLOSE box: the spectator renderer
        // (the final transcript's own), status mark inside the head + the
        // VERBATIM output tail (the owner's «leer los commands de bash»)
        toolBox = { tool -> feedBoxOf(tool) },
        finalTurn = { taskId ->
            finalTurnOf(
                taskId,
                query = { q -> client.query(q) },
                workspaceOf = workspaceOf,
                log = { message -> logger.warn { message } },
            )
        },
        // the per-action verbs: the spectator's own classification, injected
        verbs = LIVE_VERBS,
        // the card's head: the history's honest name for the live task
        // (null → the fallback stays — nothing invented)
        resolveTitle = { taskId ->
            history.ctxTasks(BotCommands.SCOPE_FOR_PICK).firstOrNull { it.sid == taskId }?.title
        },
        orphanStore = LiveOrphanStore(orphanFile),
        // the transcript feed's level — the SAME store the commands write
        verbosity = verbosity,
        // THE PRIZE LINE (the owner, 3/11): one cached read of the coding
        // plan's gifts; the publisher renders «Prizes» while a turn runs,
        // /quota keeps the detail and the taps. Channel down → null.
        gifts = {
            when (val answer = client.query(ChannelQuery.CodingPlanGifts())) {
                is QueryAnswer.Ok -> GiftsMenu.parse(answer.resultJson, System.currentTimeMillis())
                else -> null
            }
        },
        onSeal = onSeal,
        pngShots = pngShots,
        pngShotOf = pngShotOf,
        richVoice = richVoice,
    )
}

/** The single reader — knob-gated (retire-python.nu turns it on). */
@Suppress(
    "LongMethod",
    "CyclomaticComplexMethod",
    // the handler tracer rethrows EVERY exception (the poller moves on with
    // its own catch — M0 only makes the failing verb visible)
    "TooGenericExceptionCaught",
) // wiring breadth: the reader's every piece, one home
private fun buildPoller(
    cfg: DaemonConfig,
    api: TgApi?,
    pythonState: File,
    pollOn: Boolean,
    hub: LiveHub,
    client: ChannelClient,
    speak: suspend (String, Boolean, JsonObject?) -> Long?,
    /** The Bot API 10.1 twin of [speak] (the table-shaped answers); null = use the HTML leg. */
    richSpeak: suspend (String, Boolean, JsonObject?) -> Long?,
    remote: File,
    queue: InboundQueue,
    history: TasksHistory,
    // the /verbosity store (the commands WRITE it — the publisher reads it
    // per tick) and the questions' board — REQUIRED, no default: the lost
    // argument in the 10afea7/376e564 merge silently default-constructed an
    // EMPTY board and 100% of the question taps answered «no longer
    // pending» (measured 4/11). A missing board must fail the COMPILE,
    // never the owner's tap.
    verbosity: VerbositySetting,
    board: QuestionBoard,
    // /retry's ammo (Python's F22) — the last FIRED prompt's store
    lastPrompt: LastPrompt,
    // B6 — /deploy's flow (the door): the intercepts below hand it the
    // /deploy texts and the dep: taps BEFORE the dispatcher ever sees them
    deployFlow: DeployFlow,
    // the collapsed CoT blocks' taps (the cb: buttons) — the live view IS
    // the registry (it spoke the messages and holds the ids + texts)
    liveView: LivePublisher? = null,
    // U1b: the free-text prompt seam (ADR-019) — a no-op with the bus off
    promptTap: PromptTap = PromptTap(null),
    // the seal's 👍/👎 (fb: taps) — the bus producer appends turn.feedback
    onFeedback: (suspend (String, String) -> Unit)? = null,
    // U8's corrections (steer/stop/cancel) — the bus producer appends `correction`
    onCorrection: (suspend (String, String, String) -> Unit)? = null,
    // U2: /brain + /memory (the brain's HTTP door). Null = the honest unwired reply.
    brain: BrainCommands? = null,
    // E2: the metrics facade (the no-op when off) — the poller's cycles and
    // the owner's accepted updates, counted at the wiring
    metrics: Metrics = NoopMetrics,
    // M0: the attach clock — armed here (a subscribe), fired by the client's
    // stream callback (the first folded frame of that very task)
    attachClock: AttachClock = AttachClock(),
    // THE OPEN MENU MIRROR (null when the live api is missing): the dispatch
    // registers the born /mode and /plan_model_effort menus into it
    mirror: MenuMirrorRefresher? = null,
    // THE FILE VIEWER's taps (5/11) — fvm:/fvp: ride the same menu the
    // publisher attaches its doors with
    fileTaps: FileTaps? = null,
    // THE 📸 TAP's edge (25/11) — png:<id> runs silicon + the upload
    pngTaps: PngTaps? = null,
    // THE /gitdiff DOORS: the file rows' registry and the 📸 registry their
    // taps render into (a file tap ends as a photo, like any edit diff)
    pngShots: PngShots = PngShots(),
    gitMenu: GitDiffMenu = GitDiffMenu(),
    // THE AUTH SENTINEL's marker (12/11): the auth: tap's verdict, written
    // to the state dir the sentinel polls — default no-op for unwired tests
    authDismiss: (String) -> Unit = {},
    // M1: the usage tap — every dispatched command's canonical palette name
    // (the wiring binds it to the palette store's ledger)
    onCommand: (String) -> Unit = {},
    /** THE RAW LEGS (3/12): a mirrored menu is edited in place — it keeps text. */
    speakText: suspend (String, Boolean, JsonObject?) -> Long? = speak,
    richText: suspend (String, Boolean, JsonObject?) -> Long? = richSpeak,
): PollerWiring? {
    if (!pollOn) return null
    val liveApi = api ?: TgApi({ TgConfig.load(remote) })
    // THE /gitdiff TAPS: the file list's buttons render the file's diff
    // fresh at tap time and send it through the same 📸 pipeline the edit
    // diffs use (side-by-side drawer · unified card). Null shoot (no api) =
    // the honest «image door off» answer.
    val gitTaps = GitDiffTaps(
        menu = gitMenu,
        shots = pngShots,
        diffOf = { entry -> GitDiffEdge.diffOf(entry.workspace, entry.base, entry.change) },
        shoot = pngTaps?.let { taps -> { id: Int -> taps.shoot(id) } },
        say = { text -> speak(text, false, null); Unit },
    )
    // ☢️ the nuclear ladder — the daemon-side restart of EVERYTHING (the
    // owner's order overrides the old «never kill the app» rule; the
    // channel protocol stays clean — this speaks macOS directly)
    val ladder = NuclearLadder(
        edge = MacProcessEdge(),
        stopAll = {
            when (val answer = client.query(ChannelQuery.StopAll(null), timeout = 10.seconds)) {
                is QueryAnswer.Ok -> stoppedCountOf(answer.resultJson)
                else -> 0
            }
        },
        helloOk = { client.connected },
        announce = { text -> speak(text, true, null) },
    )
        val commands = BotCommands(
            ops = object : ChannelOps {
                // U8's stop/cancel taps (the bus observes, never alters): the
                // owner's stop of one turn is named on the way through; the
                // hard stop's cancel names ONLY the sids the HOST says it
                // stopped — an unanswered StopAll records nothing.
                override suspend fun query(query: ChannelQuery): QueryAnswer {
                    if (query is ChannelQuery.Stop) onCorrection?.invoke(query.taskId, "stop", "")
                    val answer = client.query(query)
                    if (query is ChannelQuery.StopAll && answer is QueryAnswer.Ok) {
                        stoppedSidsOf(answer.resultJson).forEach { sid -> onCorrection?.invoke(sid, "cancel", "") }
                    }
                    return answer
                }
                override suspend fun sendInbound(
                    text: String,
                    messageId: String,
                    receivedAt: Long,
                    attachments: List<InboundAttachment>,
                ): InboundReceipt {
                    val token = promptTap.begin(text)
                    val outbound = promptTap.prepare(text)
                    val receipt = client.sendInbound(outbound, messageId, receivedAt, attachments = attachments)
                    if (receipt == InboundReceipt.FIRED) promptTap.fired(token) else promptTap.dropped(token)
                    return receipt
                }

                // the ✍️ armed order: direct to the named session (the fork's
                // inbound taskId), AWAITED — the fork's rejection is the reply
                // (fire-and-forget said «delivered» to a sessionNotFound, 2/11)
                override suspend fun sendOrder(
                    text: String,
                    messageId: String,
                    receivedAt: Long,
                    taskId: String,
                ): InboundAnswer {
                    val token = promptTap.begin(text, knownSid = taskId)
                    val outbound = promptTap.prepare(text)
                    val answer = client.sendOrderAwait(outbound, messageId, receivedAt, taskId)
                    if (answer is InboundAnswer.Answered) promptTap.fired(token) else promptTap.dropped(token)
                    return answer
                }

                // STEER: the running turn's redirection (the fork's `steer` frame, awaited)
                override suspend fun steer(taskId: String, text: String): SteerAnswer {
                    onCorrection?.invoke(taskId, "steer", text) // U8: the owner's correction, observed
                    return client.steer(taskId, text)
                }

                // HARD STEER (the fork's cap «steer:interrupt»): the same frame
                // with requestedDelivery=interrupt — the text goes in AND the
                // current model step is cut. Only sent when the cap was
                // announced (an old host would ignore the field and guide).
                override suspend fun hardSteer(taskId: String, text: String): SteerAnswer {
                    onCorrection?.invoke(taskId, "steer", text) // the same owner correction, observed
                    return client.steer(taskId, text, SteerDelivery.INTERRUPT)
                }

                override fun supportsHardSteer(): Boolean = client.speaks(ChannelSpec.CAP_STEER_INTERRUPT)

                // THE OWNER'S RESPONSE: the fork's respond frame, awaited —
                // the host's own truth comes back as the tap's answer
                override suspend fun respondQuestion(frame: ClientFrame.Respond) = client.respond(frame)

                override suspend fun sendInboundAwait(
                    text: String,
                    messageId: String,
                    receivedAt: Long,
                    bindTaskId: String?,
                ): InboundAnswer {
                    val token = promptTap.begin(text, knownSid = bindTaskId)
                    val outbound = promptTap.prepare(text)
                    val answer = client.sendInboundAwait(outbound, messageId, receivedAt, bindTaskId)
                    if (answer is InboundAnswer.Answered) promptTap.fired(token) else promptTap.dropped(token)
                    return answer
                }

                // THE ATOMIC BIND (the fork's cap «bind», d8510c23): only with
                // the announced cap — an old server would ignore the field and the
                // text would land in the wrong conversation
                override fun supportsBind(): Boolean = client.speaks("bind")

                // THE /plan ROWS' PER-PLAN QUOTA (the fork's cap
                // queries:quotaProvider): an old host ignores the providerId
                // field and answers the ACTIVE plan — the gate keeps that
                // misleading answer off another plan's row
                override fun speaksQuotaProvider(): Boolean = client.speaks("queries:quotaProvider")

                override suspend fun enqueueInbound(text: String, messageId: String, receivedAt: Long) =
                    queue.add(text, messageId, receivedAt)

                override suspend fun queueEntries(): List<QueuedText> =
                    queue.entries().map { QueuedText(it.text, it.messageId, it.receivedAt) }

                override suspend fun queueTake(messageId: String): QueuedText? =
                    queue.take(messageId)?.let { QueuedText(it.text, it.messageId, it.receivedAt) }

                override suspend fun subscribe(taskId: String, workspacePath: String) {
                    // THE REBURST'S LAW (11/11): subscribing a task whose turn
                    // is ALREADY live re-states its in-flight content (the
                    // fork's subscribe burst) — the live windows die FIRST,
                    // the same arc the stream watchdog uses before its own
                    // resubscribe (measured: without the cut the re-stated
                    // first deltas doubled the answer's first word). A fresh
                    // task's subscribe rebases nothing (an unborn turn's
                    // windows do not exist).
                    hub.rebase(taskId)
                    // M0: the attach's clock starts at the FRAME, not at the
                    // tap — the tap's own handling is timed by the handler
                    // metric; this one measures the wire's first answer.
                    attachClock.arm(taskId)
                    // M3: the FOCUS law — the task being left is unsubscribed
                    // (the map stops growing with every tap; the reconnect
                    // replays only live work). Child topics are not focus.
                    client.subscribeFocus(taskId, workspacePath)
                }

                override suspend fun subscribeChild(taskId: String, workspacePath: String) {
                    // M5: the child's topic — a PLAIN subscribe: the parent's
                    // focus keeps its own subscription (the owner watches a
                    // child while the parent's card stays fed).
                    attachClock.arm(taskId)
                    client.subscribe(taskId, workspacePath)
                }
            },
        hub = hub,
        daemonReset = {
            // The cross-restart single-flight (the 08:42 loop's lesson: each
            // extra ☢️ tap ran a FULL ladder, and the ladder's own kickstart
            // resets any in-memory gate): the gate file's MTIME is the clock
            // — a start younger than the debounce is a double-trigger,
            // honestly refused; a crash leaves it stale and the next pass.
            val gate = File(pythonState, NUCLEAR_GATE)
            val ageMs = System.currentTimeMillis() - gate.lastModified()
            if (gate.exists() && ageMs in 0 until NUCLEAR_DEBOUNCE_MS) {
                "REFUSED: another nuclear started ${ageMs / 1000}s ago — wait for its summary " +
                    "(single-flight; survives the nuclear's own kickstart)"
            } else {
                gate.writeText("started") // the write IS the mtime stamp
                hub.clear()
                client.reset() // subscriptions die with the socket — the reconnect replays nothing stale
                ladder.run().summary()
            }
        },
        // Python's ctx_tasks + model_selection — the same two sqlite files the spectator reads
        history = history,
        defaultWorkspacePath = File(File(cfg.baseDir, "workspace"), "default").absolutePath,
        // M1: the palette's ledger tap — the SAME store the refresher reads
        onCommand = onCommand,
        verbosity = verbosity,
        board = board,
        quotaDirect = quotaDirectRung(cfg),
        directQuotaMark = directQuotaMarkRung(cfg),
        blockTaps = liveView,
        // the collapsed outputs' pager (the same publisher owns both
        // registries: the tap edits the message it spoke)
        boxTaps = liveView,
        fileTaps = fileTaps,
        png = { id -> pngTaps?.shoot(id) },
        authDismiss = authDismiss,
        lastPrompt = lastPrompt,
        brain = brain,
        // THE OWNER'S ID — the SAME config read /deploy's door makes
        // (`TgConfig.load(remote).ownerUserId`): the destructive taps'
        // second lock reads the config at the tap, one truth, no copy.
        ownerUserId = { TgConfig.load(remote).ownerUserId },
        // THE 👍/👎 TAP (audit: the first preference data): the strike is
        // handed to the wiring's bus producer (a no-op when the bus is off).
        onFeedback = onFeedback,
    )
    // THE MIRROR'S RENDERERS (the late bind — the refresher was born
    // before the commands): the commands own the ONE render path per menu,
    // so a mirrored refresh is byte-identical to the command's own reply.
    mirror?.bindRenderers(
        plan = { ws, title -> commands.planMenuRender(ws, title) },
        model = { ws, title -> commands.modelMenuRender(ws, title) },
        effort = { ws, title -> commands.effortMenuRender(ws, title) },
    )
    // THE BOOT DEFAULT LADDER (the owner's 11/11: «when the bot
    // initializes, or when it reloads… it must pick in that order» [translated]): ONE run at
    // boot — the first plan WITH tokens applies itself, only changes and
    // failures speak. The channel waits bounded (a spaced poll, never a
    // busy wait); a channel that never comes up skips the ladder honestly.
    val bootLadder: suspend () -> Unit = {
        val up = awaitChannelUp(client::connected)
        when {
            !up -> logger.info {
                "boot default ladder skipped — the channel never came up in ${BOOT_LADDER_WAIT_MS}ms"
            }

            else -> {
                val outcome = commands.applyDefaultLadder()
                logger.info { "boot default ladder: speak=${outcome.speak} — ${outcome.text.take(140)}" }
                if (outcome.speak) speak(outcome.text, true, null)
            }
        }
    }
    // THE QUOTA WATCHER (audit item 5): one read-only pass every
    // `quota_watch_min`, its hysteresis state in its own file, every alert
    // LOUD on the commands lane. The knob is read at boot like the others;
    // OFF means the object is never constructed (the event_bus law).
    val quotaKnob = QuotaWatchKnob.load(File(cfg.homeDir, SendKnob.FILE_NAME))
    if (quotaKnob.warning != null) logger.warn { "quota watcher: ${quotaKnob.warning}" }
    val quotaWatch = if (!quotaKnob.on) {
        null
    } else {
        QuotaWatch(
            snapshot = { commands.quotaSnapshot() },
            providerLimit = providerLimitReason(File(cfg.homeDir, "state")),
            deliver = { text -> speak(text, true, null) },
            stateFile = File(File(cfg.homeDir, "state"), "quota-alerts.json"),
            thresholdPct = quotaKnob.thresholdPct,
            every = quotaKnob.everyMinutes.minutes,
        )
    }
    // /ram_clean's log home — captured BEFORE the dispatch closure: inside
    // it, `cfg` is the poller's per-cycle TgConfig and shadows THIS cfg
    // (the DaemonConfig that owns homeDir); a named val keeps the closure
    // reading the right one.
    val logsDir = File(cfg.homeDir, "logs")
    return PollerWiring(
        poller = Poller(
        api = liveApi,
        offsetFile = File(pythonState, "tg-offset"), // Python's own cursor — the torch passes at retirement
        // the bot explains its own silences: a long mute window ends with the
        // apology (loud — the owner must learn WHY it was quiet, from the bot)
        onReconnected = { window -> speak(window.render(), true, null) },
        // U9/F1: a cursor that was never live (fresh state / poisoned file)
        // means the fetched backlog was CONSUMED, not replayed — a silent
        // drop would be a lie by omission, so the owner hears it
        onCursorLost = { skipped -> speak(cursorLostText(skipped), true, null) },
        // E2: one completed pass of the reader — whatever it fetched
        onCycle = { metrics.pollerCycle() },
        dispatch = { cfg, update ->
            // the buttons' dispatch: a tap is answered (the toast) and runs
            // as the owner's typed words; a message is the words themselves
            // M0: the handler clock — the poller is ONE consumer, so this
            // duration is the time every later tap waits behind.
            val handlerStartedAt = System.nanoTime()
            val verb = when (update) {
                is InboundUpdate.Message -> HandlerVerb.ofText(update.text)
                is InboundUpdate.Attachment -> HandlerVerb.ATTACHMENT
                is InboundUpdate.Callback -> HandlerVerb.ofCallback(update.data)
            }
            try {
                when (update) {
                    is InboundUpdate.Message -> {
                        metrics.pollerInbound()
                        // F23: 👀 the second the words are in, ✅ once handled —
                        // feedback on the owner's own message, zero new messages
                        Ack.react(liveApi, cfg, update.messageId, Ack.RECEIVED)
                        // FILES OUT + /diff (30/10): the two commands that need
                        // the wiring's own throats (the multipart upload; the
                        // snapshot query + the mini-diff render) — intercepted
                        // BEFORE the text dispatcher, which never sees them.
                        // B6: /deploy joins the pattern — the anti-suicide door
                        // lives HERE, never in the free-text router.
                        dispatchMessage(
                            liveApi,
                            cfg,
                            logsDir,
                            client,
                            history,
                            commands,
                            speak,
                            richSpeak,
                            speakText,
                            richText,
                            deployFlow,
                            mirror,
                            update,
                            gitMenu = gitMenu,
                        )
                        Ack.react(liveApi, cfg, update.messageId, Ack.HANDLED)
                    }

                    is InboundUpdate.Attachment -> {
                        metrics.pollerInbound()
                        dispatchAttachment(
                            liveApi,
                            cfg,
                            pythonState,
                            client,
                            speak,
                            prompts = promptTap,
                            update = update,
                        )
                    }

                    is InboundUpdate.Callback -> {
                        metrics.pollerCallback()
                        answerCallback(liveApi, update.callbackId)
                        when {
                            // B6 — the deploy taps: intercepted BEFORE the
                            // callback fallback (the sst: law: a stray data must
                            // never ride to the agent as the owner's own words —
                            // «/deploy go» launching a build would be the graver bug)
                            update.data.startsWith("dep:") ->
                                deployFlow.onTap(update.data.removePrefix("dep:"), update.fromId)

                            // /fleet_deploy_n's picker (10/12): the same law —
                            // the card's buttons carry the mask, the tap names
                            // its own message, and nothing reaches the agent.
                            update.data.startsWith(DeployPicks.PREFIX) ->
                                deployFlow.onPicksTap(
                                    update.data.removePrefix(DeployPicks.PREFIX),
                                    update.fromId,
                                    update.messageId,
                                )

                            // THE /gitdiff TAPS (1/1): the file rows' two 📸
                            // doors — intercepted before the callback fallback
                            // (a stray gd: must never ride to the agent as the
                            // owner's own words).
                            update.data.startsWith(GitDiffMenu.PREFIX) ->
                                gitTaps.tap(update.data, update.messageId)

                            else -> commands.onCallback(update.data, update.updateId, update.fromId)
                                ?.let { reply ->
                                    speakReply(mirror, cfg.chatId, reply, richSpeak, speak, richText, speakText)
                                }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // cancellation is the daemon's own — never logged as a handler failure
            } catch (e: Exception) {
                // the poller already moves on (its own catch) — the TRACE is
                // this line: verb + update id name the exact handler that died
                logger.warn(e) { "handler $verb FAILED on update ${update.updateId} — propagating" }
                throw e
            } finally {
                metrics.handler(verb, (System.nanoTime() - handlerStartedAt) / NANOS_PER_MS)
            }
        },
        ),
        bootLadder = bootLadder,
        // THE FIREHOSE PUMP'S SHARED HANDLER (2/12): the render bot's taps
        // run through THIS instance — one registry, one owner gate.
        commands = commands,
        // THE QUOTA WATCHER (audit item 5): the knob decides whether it
        // exists at all (OFF = not even constructed, the event_bus law).
        quotaWatch = quotaWatch,
    )
}

/** What [buildPoller] answers: the poller AND the boot default ladder (the commands live inside). */
internal data class PollerWiring(
    val poller: Poller,
    val bootLadder: suspend () -> Unit,
    /**
     * THE FIREHOSE PUMP'S SHARED HANDLER (2/12): the callbacks of the render
     * bot's messages (📸 PNG, CoT expand, box fold, card lanes) run through
     * the SAME commands instance — one registry, one owner gate.
     */
    val commands: BotCommands,
    /** The quota watcher (audit item 5) — null with the `quota_watch` knob off. */
    val quotaWatch: QuotaWatch? = null,
)

/**
 * ATTACHMENTS IN (30/10): the owner's photo/document — downloaded with the
 * bot's own token into the daemon's state, then the inbound frame rides it
 * (localPath; the caption is the prompt). Honest per outcome: too big → the
 * 20 MB law named; the download failing → the error said; the channel down
 * → downloaded-but-NOT-delivered; the busy conversation → the server's own
 * refusal (the F17 queue is TEXT-only by design).
 */
@Suppress("TooGenericExceptionCaught") // the download leg: any failure speaks honestly, never crashes the poller
private suspend fun dispatchAttachment(
    api: TgApi,
    cfg: TgConfig,
    pythonState: File,
    client: ChannelClient,
    speak: suspend (String, Boolean, JsonObject?) -> Long?,
    prompts: PromptTap,
    update: InboundUpdate.Attachment,
) {
    Ack.react(api, cfg, update.messageId, Ack.RECEIVED)
    val refusal = attachmentRefusal(update.sizeBytes)
    if (refusal != null) {
        logger.info { "attachment ${update.updateId}: REFUSED — ${update.filename} ${update.sizeBytes ?: 0} bytes" }
        speak(refusal, false, null)
        Ack.react(api, cfg, update.messageId, Ack.HANDLED)
        return
    }
    try {
        val dir = File(pythonState, ATTACHMENTS_DIR).apply { mkdirs() }
        val target = File(dir, "${update.updateId}-${attachmentFilename(update.filename)}")
        val bytes = api.downloadFile(update.fileId, target)
        // THE VOICE LAW (13/11): an audio attachment is HEARD, not just
        // stored — the local whisper speaks it first and the transcript
        // rides as the prompt's real text (the audio still travels as the
        // file). A failed/slow transcription degrades honestly: the caption
        // alone, the log's word, nothing invented.
        val transcript = when (update.kind) {
            "audio" -> VoiceTranscribe.DEFAULT.transcribe(target)
            else -> null
        }
        val promptText = VoiceTranscribe.promptOf(update.caption, transcript)
        val att = InboundAttachment(
            id = "att-${update.updateId}",
            kind = update.kind,
            filename = update.filename,
            mimeType = update.mimeType,
            sizeBytes = bytes,
            localPath = target.absolutePath,
        )
        val token = prompts.begin(promptText)
        val outbound = prompts.prepare(promptText)
        val fired = client.sendInbound(
            outbound,
            "tg-${update.updateId}-att",
            System.currentTimeMillis(),
            attachments = listOf(att),
        )
        if (fired == InboundReceipt.FIRED) prompts.fired(token) else prompts.dropped(token)
        logger.info {
            "attachment ${update.updateId}: ${update.filename} ($bytes bytes) " +
                "transcribed=${transcript != null} " +
                "${if (fired == InboundReceipt.FIRED) "delivered" else "NOT delivered (channel down)"}"
        }
        if (fired != InboundReceipt.FIRED) {
            speak(
                "📡 The channel to the app is down — «${update.filename}» was downloaded but " +
                    "NOT delivered; retry in a moment.",
                false,
                null,
            )
        }
    } catch (e: CancellationException) {
        throw e // cancellation is not an attachment failure — shutdown must not speak lies
    } catch (e: Exception) {
        logger.warn(e) { "attachment ${update.updateId} failed: ${e.message}" }
        speak("⚠️ No pude bajar «${update.filename}» (${e.message}) — mandalo de nuevo.", false, null)
    }
    Ack.react(api, cfg, update.messageId, Ack.HANDLED)
}


/** The nuclear gate's file (mtime = the last start) and its double-trigger window. */
private const val NUCLEAR_GATE = "nuclear-last"
private const val NUCLEAR_DEBOUNCE_MS = 180_000L

/** The pump clock's unit step (M0): nanoTime is monotonic, the metric speaks ms. */
private const val NANOS_PER_MS = 1_000_000L

/** M2's reconnect snapshot read: light (one message), bounded — a dead channel is silence. */
private val SNAPSHOT_BUDGET = 3.seconds

/** M2's mailbox: the retired StreamEffects' exact shape — 256 slots, 45 s per item. */
private const val STREAM_EFFECT_SLOTS = 256
private val STREAM_EFFECT_BUDGET = 45.seconds

/** The mailbox's observer: drops, failures and timeouts as data (kap's MailboxEvent). */
private fun logStreamEffectEvent(event: MailboxEvent<StreamEffect>) {
    when (event) {
        is MailboxEvent.Dropped -> logger.warn {
            "effect ${event.item::class.simpleName} DROPPED (queue full, ${event.drops} total) — the pump keeps reading"
        }

        is MailboxEvent.Failed -> logger.warn(event.error) {
            "effect ${event.item::class.simpleName} FAILED — the pump is unaffected"
        }

        is MailboxEvent.TimedOut -> logger.warn {
            "effect ${event.item::class.simpleName} exceeded ${event.budget} — abandoned"
        }
    }
}

/**
 * THE MIRROR'S REGISTRATION LEG: speak the reply and, when it carries the
 * open-menu mark AND the send flew with an id, register THAT message —
 * the fork's config_option_update will edit it in place from now on. A
 * parked/failed send (null id, the shadow/dry-run legs) registers nothing:
 * there is no message to mirror, the honest nothing.
 */
private suspend fun speakReply(
    mirror: MenuMirrorRefresher?,
    chatId: JsonElement,
    reply: BotReply,
    richSpeak: suspend (String, Boolean, JsonObject?) -> Long?,
    speak: suspend (String, Boolean, JsonObject?) -> Long?,
    /** THE RAW LEGS (3/12): an open-menu reply is EDITED in place by the
     *  mirror — it must stay text, so a photo can never be its shape. */
    richText: suspend (String, Boolean, JsonObject?) -> Long? = richSpeak,
    speakText: suspend (String, Boolean, JsonObject?) -> Long? = speak,
) {
    // THE MIRROR'S LAW: a mirrored menu keeps the text legs (the fork's
    // config_option_update edits THAT message); every other answer is born
    // once and rides the carbon lane first (the owner's 3/12 order).
    val richLeg = if (reply.mirror != null) richText else richSpeak
    val textLeg = if (reply.mirror != null) speakText else speak
    val messageId = reply.rich?.let { richLeg(it, false, reply.markup) }
        ?: textLeg(reply.text, false, reply.markup)
    val mark = reply.mirror
    if (mark != null && messageId != null) {
        mirror?.noteMenu(mark.taskId, mark, messageId, chatId, reply.text)
    }
}

/**
 * The free-text dispatch: /deploy, /file, /diff, /ram_clean and
 * /fleet_healthcheck take the wiring's own throats (B6's anti-suicide
 * door; the multipart upload; the snapshot query + the mini-diff render;
 * the two machine commands' shared nu edge) — everything else is the
 * dispatcher's (the commands, then the route). The deploy flow speaks
 * through its OWN say (the door's receipt is the announce's message id),
 * so it returns nothing here.
 */
@Suppress("LongParameterList", "CyclomaticComplexMethod") // the wiring's breadth + one branch per route
private suspend fun dispatchMessage(
    api: TgApi,
    cfg: TgConfig,
    logsDir: File,
    client: ChannelClient,
    history: TasksHistory,
    commands: BotCommands,
    speak: suspend (String, Boolean, JsonObject?) -> Long?,
    richSpeak: suspend (String, Boolean, JsonObject?) -> Long?,
    /** THE RAW LEGS (3/12): a mirrored menu keeps text — see [speakReply]. */
    speakText: suspend (String, Boolean, JsonObject?) -> Long? = speak,
    richText: suspend (String, Boolean, JsonObject?) -> Long? = richSpeak,
    deployFlow: DeployFlow,
    mirror: MenuMirrorRefresher?,
    update: InboundUpdate.Message,
    // THE /gitdiff REGISTRY: the command registers the listed files here and
    // each row's `gd:<id>:<view>` tap reads its entry back at tap time.
    gitMenu: GitDiffMenu = GitDiffMenu(),
) {
    when {
        // /gitdiff (1/1): the working tree's changed files on the active
        // conversation's workspace — a list whose every file carries the two
        // 📸 doors; the `gd:` taps re-read the diff fresh and send the picture.
        update.text == GitDiffMenu.COMMAND || update.text.startsWith(GitDiffMenu.COMMAND_PREFIX) ->
            GitDiffCommands.now(client, gitMenu).let { reply ->
                if (richSpeak(reply.text, false, reply.markup) == null) speak(reply.text, false, reply.markup)
            }
        update.text == "/deploy" || update.text.startsWith("/deploy ") ->
            deployFlow.onText(update.text.removePrefix("/deploy"), update.fromId)

        update.text.startsWith("/file") ->
            speak(filesOut(api, cfg, update.text.removePrefix("/file")), false, null)

        // /diff rides the rich envelope too (the hunks are a `pre` now);
        // a rejection falls back to the same HTML through sendMessage.
        update.text == "/diff" || update.text.startsWith("/diff ") ->
            diffNow(client, history, update.text.removePrefix("/diff")).let { text ->
                if (richSpeak(text, false, null) == null) speak(text, false, null)
            }

        // /ram_clean (22/11): the fleet's ram-clean run BY the daemon — the
        // process edge needs the wiring's own throat (a subprocess with a
        // budget), the plan/gate/render are RamCleanCommands' pure half
        update.text == "/ram_clean" || update.text.startsWith("/ram_clean ") ->
            answerFleet(
                ramCleanNow(update.text.removePrefix("/ram_clean"), update.fromId, cfg.ownerUserId, logsDir),
                richSpeak,
                speak,
            )

        // /fleet_healthcheck (22/11): the ecosystem battery on the phone —
        // the same edge as /ram_clean, --fix by default (the owner's GO),
        // `check` = the read-only word
        update.text == "/fleet_healthcheck" || update.text.startsWith("/fleet_healthcheck ") ->
            answerFleet(
                fleetCheckNow(update.text.removePrefix("/fleet_healthcheck"), update.fromId, cfg.ownerUserId, logsDir),
                richSpeak,
                speak,
            )

        // /fleet_<verbo> (24/11): EVERY nu command of the Mac behind ONE phone
        // door. The hub owns the table — `fleet list --json` — and the daemon
        // reads it at call time, so a script that lands today is a command
        // today. `/fleet` and `/fleet_list` speak the list; the deploy verbs
        // ride the deploy flow (launchd one-shot: a ten-minute build must
        // never die at the runner's budget) and speak through their own say.
        FleetCommands.isFleet(update.text) ->
            fleetDispatch(update.text, update.fromId, cfg.ownerUserId, logsDir, deployFlow, speak, richSpeak)

        else -> commands.handle(update.text, update.updateId)
            ?.let { reply -> speakReply(mirror, cfg.chatId, reply, richSpeak, speak, richText, speakText) }
    }
}

/**
 * /fleet_<verbo> — the family's front door: the deploy legs ride [DeployFlow]
 * (launchd one-shot, and the flow speaks for itself), everything else answers
 * through the commands lane — as a RICH HTML message when the body is
 * table-shaped (Bot API 10.1), the HTML `<pre>` otherwise.
 */
private suspend fun fleetDispatch(
    text: String,
    fromId: Long?,
    owner: Long?,
    logsDir: File,
    deploy: DeployFlow,
    speak: suspend (String, Boolean, JsonObject?) -> Long?,
    richSpeak: suspend (String, Boolean, JsonObject?) -> Long?,
) {
    // /fleet_deploy_n (10/12): the PICKER lives on the phone as a card
    // whose buttons carry the mask — it never rides the runner (a TTY
    // screen cannot run under the daemon) and never needs a remembered id.
    // One table, one branch per door: the picker, the deploy legs, the
    // hard restart, then the generic runner.
    val leg = FleetCommands.deployTarget(text)
    when {
        FleetCommands.isDeployPicks(text) -> deploy.onPicksText()
        leg != null -> deploy.onText(leg, fromId)
        FleetCommands.isRestartZcode(text) && FleetCommands.isRestartLive(text) ->
            restartZcodeNow(fromId, owner, logsDir, speak)
        else -> answerFleet(fleetNow(text, fromId, owner, logsDir), richSpeak, speak)
    }
}

/**
 * `/fleet_restart_zcode` — the owner gate, then the Ghostty tab outside
 * ZCode (the verb SIGKILLs the app; the generic runner would die with it).
 * The tab's own receipt is the reply.
 */
private suspend fun restartZcodeNow(
    fromId: Long?,
    owner: Long?,
    logsDir: File,
    speak: suspend (String, Boolean, JsonObject?) -> Long?,
) {
    val refusal = FleetCommands.gate(fromId, owner)
    if (refusal != null) {
        speak(refusal, false, null)
        return
    }
    val logPath = logsDir.resolve(FleetCommands.logFileFor(VERB))
    logger.info { "fleet $VERB: the owner gate passed — arming the Ghostty tab (log: $logPath)" }
    val spawn = RestartSpawn(logFile = logPath)
    speak(spawn.restart(), false, null)
}

/** Rich when the answer is table-shaped, the HTML `<pre>` when it is not (or when rich is refused). */
private suspend fun answerFleet(
    reply: FleetCommands.Reply,
    richSpeak: suspend (String, Boolean, JsonObject?) -> Long?,
    speak: suspend (String, Boolean, JsonObject?) -> Long?,
) {
    val rich = reply.rich
    if (rich != null && richSpeak(rich, false, null) != null) return
    speak(reply.plain, false, null)
}

/**
 * /fleet_<verbo> — the generic edge: discovery (`fleet list --json`) → owner
 * gate → [NuScriptRunner.run] → the phone render. `/fleet` and `/fleet list`
 * answer the table itself. A verb the hub does not know is refused BY NAME
 * with the near matches; a discovery that fails says so before anything runs.
 */
private fun fleetNow(text: String, fromId: Long?, owner: Long?, logsDir: File): FleetCommands.Reply {
    val call = FleetCommands.callOf(text)
    val verbs = discoverVerbs(logsDir)
    val verb = call.verb ?: "list"
    return if (verb == "list") {
        FleetCommands.Reply(FleetCommands.listText(verbs), null)
    } else {
        fleetRun(verb, call.argv, fromId, owner, verbs, logsDir)
    }
}

/** The discovery run — one `fleet list --json`; a failed one answers no verbs. */
private fun discoverVerbs(logsDir: File): List<FleetCommands.Verb> {
    val run = NuScriptRunner.run(
        FleetCommands.SCRIPT,
        FleetCommands.discoveryArgv(),
        File(logsDir, FleetCommands.DISCOVERY_LOG),
    )
    return (run as? NuScriptRunner.Run.Ran)?.let { FleetCommands.parse(it.out) } ?: emptyList()
}

/** The gate, then the verb (or the honest refusal) — one expression, no ladder. */
private fun fleetRun(
    verb: String,
    argv: List<String>,
    fromId: Long?,
    owner: Long?,
    verbs: List<FleetCommands.Verb>,
    logsDir: File,
): FleetCommands.Reply {
    val refusal = FleetCommands.gate(fromId, owner)
    return if (refusal != null) {
        FleetCommands.Reply(refusal, null)
    } else if (verbs.isEmpty()) {
        FleetCommands.Reply(FleetCommands.DISCOVERY_FAILED, null)
    } else {
        verbs.firstOrNull { it.name == verb }?.let { row -> runVerb(row, argv, logsDir) }
            ?: FleetCommands.Reply(FleetCommands.unknown(verb, verbs), null)
    }
}

/** One verb's run: the hub's script, the owner's words, the two renders. */
private fun runVerb(row: FleetCommands.Verb, argv: List<String>, logsDir: File): FleetCommands.Reply {
    if (FleetCommands.missingRequired(row.arguments, argv)) {
        return FleetCommands.Reply(FleetCommands.usageOf(row), null)
    }
    val logFile = File(logsDir, FleetCommands.logFileFor(row.name))
    val mode = argv.joinToString(" ").ifEmpty { "-" }
    return when (val run = NuScriptRunner.run(row.script, argv, logFile)) {
        is NuScriptRunner.Run.Ran -> {
            // the dispatch's own line: the next "no anda" has an answer here
            logger.info { "fleet ${row.name} [${mode}] -> exit ${run.exit} in ${run.tookMs}ms" }
            FleetCommands.Reply(
                plain = NuScriptRunner.render(
                    emoji = "🧰",
                    label = "fleet " + row.name,
                    mode = mode,
                    exit = run.exit,
                    tookMs = run.tookMs,
                    out = run.out,
                    logPath = logFile.absolutePath,
                ),
                rich = FleetCommands.richOf(row, argv, run.exit, run.tookMs, run.out),
            )
        }

        is NuScriptRunner.Run.TimedOut -> {
            logger.warn { "fleet ${row.name} [${mode}] TIMED OUT after ${NuScriptRunner.BUDGET_SECONDS}s" }
            FleetCommands.Reply(FleetCommands.timeout(row.name, NuScriptRunner.BUDGET_SECONDS), null)
        }

        is NuScriptRunner.Run.Errored -> {
            logger.warn { "fleet ${row.name} [${mode}] could not spawn: ${run.reason}" }
            FleetCommands.Reply(FleetCommands.ERRORED + run.reason, null)
        }
    }
}

/**
 * FILES OUT (30/10): /file <ruta-absoluta> — the file flies as a Telegram
 * DOCUMENT (the transport's multipart sendDocument leg). The plan's honest
 * ladder: not absolute → said; missing → said; a directory → said; over
 * 20 MB → the cap named. The upload failing speaks its error. The bot's
 * own chat is the destination (the owner's phone).
 */
@Suppress("TooGenericExceptionCaught") // the upload leg: any failure speaks honestly, never crashes the poller
private suspend fun filesOut(api: TgApi, cfg: TgConfig, rest: String): String {
    val plan = FilesCommands.planFileSend(rest)
    val file = plan.file ?: return plan.refusal ?: "🤷 /file: nothing to send"
    return try {
        api.upload(
            "sendDocument",
            mapOf("chat_id" to cfg.chatId.toString().trim('"')),
            "document",
            file,
        )
        logger.info { "file OUT: ${file.absolutePath} (${file.length()} bytes) → sendDocument" }
        "📎 <code>${file.name}</code> (${file.length() / BYTES_K}K) went out as a document."
    } catch (e: CancellationException) {
        throw e // cancellation is not a send failure — no «No pude mandar» lie on shutdown
    } catch (e: Exception) {
        logger.warn(e) { "file OUT failed: ${file.absolutePath}: ${e.message}" }
        "⚠️ No pude mandar «${file.name}»: ${e.message}"
    }
}

/**
 * /ram_clean — the process edge: plan → owner gate → [NuScriptRunner.run]
 * → the phone render. The script's own ancestry protection walks ppid from
 * the spawned nu, so THIS daemon rides the protect-set (the drill can
 * clean around its own runner). The full output lands in the logs dir
 * (last run = the whole truth; the ledger keeps the history), and a
 * failure speaks honestly — the poller never dies for a cleaning.
 */
private fun ramCleanNow(rest: String, fromId: Long?, owner: Long?, logsDir: File): FleetCommands.Reply {
    val plan = RamCleanCommands.gate(RamCleanCommands.plan(rest), fromId, owner)
    if (plan is RamCleanCommands.Plan.Refused) return FleetCommands.Reply(plan.reason, null)
    val logFile = File(logsDir, RamCleanCommands.LOG_FILE_NAME)
    val mode = if (plan is RamCleanCommands.Plan.Clean) "clean" else "report"
    return when (val run = NuScriptRunner.run(RamCleanCommands.SCRIPT, plan.argv, logFile)) {
        is NuScriptRunner.Run.Ran -> FleetCommands.Reply(
            plain = NuScriptRunner.render(
                emoji = "🧹",
                label = "ram-clean",
                mode = mode,
                exit = run.exit,
                tookMs = run.tookMs,
                out = run.out,
                logPath = logFile.absolutePath,
            ),
            rich = FleetCommands.richOf("ram-clean", mode, run.exit, run.tookMs, run.out),
        )

        is NuScriptRunner.Run.TimedOut ->
            FleetCommands.Reply(RamCleanCommands.timeout(NuScriptRunner.BUDGET_SECONDS), null)

        is NuScriptRunner.Run.Errored -> FleetCommands.Reply(RamCleanCommands.ERRORED + run.reason, null)
    }
}

/**
 * /fleet_healthcheck — the SAME edge, the battery's own words: the whole
 * ecosystem's verdict table on the phone, `--fix` by default (the owner's
 * ruling), `check` = the read-only word. The worst case measured is ~15 s
 * (fixes fire + the 8 s settle + the re-run), well inside the shared
 * budget; the verdict line sits at the END of the battery's output, which
 * is exactly what the head+tail render keeps.
 */
private fun fleetCheckNow(rest: String, fromId: Long?, owner: Long?, logsDir: File): FleetCommands.Reply {
    val plan = FleetHealthcheckCommands.gate(FleetHealthcheckCommands.plan(rest), fromId, owner)
    if (plan is FleetHealthcheckCommands.Plan.Refused) return FleetCommands.Reply(plan.reason, null)
    val logFile = File(logsDir, FleetHealthcheckCommands.LOG_FILE_NAME)
    val mode = if (plan is FleetHealthcheckCommands.Plan.Fix) "fix" else "check"
    return when (val run = NuScriptRunner.run(FleetHealthcheckCommands.SCRIPT, plan.argv, logFile)) {
        is NuScriptRunner.Run.Ran -> FleetCommands.Reply(
            plain = NuScriptRunner.render(
                emoji = "🩺",
                label = "fleet-healthcheck",
                mode = mode,
                exit = run.exit,
                tookMs = run.tookMs,
                out = run.out,
                logPath = logFile.absolutePath,
            ),
            rich = FleetCommands.richOf("fleet-healthcheck", mode, run.exit, run.tookMs, run.out),
        )

        is NuScriptRunner.Run.TimedOut ->
            FleetCommands.Reply(FleetHealthcheckCommands.timeout(NuScriptRunner.BUDGET_SECONDS), null)

        is NuScriptRunner.Run.Errored -> FleetCommands.Reply(FleetHealthcheckCommands.ERRORED + run.reason, null)
    }
}

/**
 * /diff — the CURRENT turn's file changes, straight from the taskSnapshot's
 * own fileChanges (the fork's fileChangeTracker serialized form). Bare =
 * the last turn; `/diff all` = the whole session. The reply rides the
 * commands lane (text only): big files point at /file.
 */
/** Pure JSON parse — never suspends, so a failure is a plain value. */
private fun jsonObjectOrNull(text: String): JsonObject? =
    runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()

@Suppress("ReturnCount") // the honesty ladder: down, no conversation, answered, failed — one exit each
private suspend fun diffNow(client: ChannelClient, history: TasksHistory, rest: String): String {
    val ctx = when (val answer = client.query(ChannelQuery.BotStatus)) {
        is QueryAnswer.Ok -> (jsonObjectOrNull(answer.resultJson)?.get("context") as? JsonObject)
            ?: return DIFF_DOWN
        else -> return DIFF_DOWN
    }
    val taskId = (ctx.get("activeTaskId") as? JsonPrimitive)?.content
        ?: return "📭 No active conversation — /tasks and tap a row; /diff reads the files it changed."
    val ws = (ctx.get("workspacePath") as? JsonPrimitive)?.content
    return when (val answer = client.query(ChannelQuery.TaskSnapshot(taskId, ws))) {
        is QueryAnswer.Ok -> {
            val all = rest.trim().equals("all", ignoreCase = true)
            val files = FilesCommands.changedFilesOf(answer.resultJson, all)
            // A failed title lookup falls back to the sid tail — the degrade IS
            // the answer (the diff below is what matters).
            @Suppress("SwallowedException", "TooGenericExceptionCaught")
            val title = try {
                history.ctxTasks(BotCommands.SCOPE_FOR_PICK)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }.firstOrNull { it.sid == taskId }?.title?.takeIf { it.isNotEmpty() }
                ?: taskId.takeLast(SID_TAIL)
            "📄 «$title»\n" + FilesCommands.renderDiff(files, all, DIFF_REPLY_CAP)
        }

        is QueryAnswer.Unavailable -> DIFF_DOWN

        is QueryAnswer.Failed -> "⚠️ /diff failed (${answer.code}): ${answer.message ?: "?"}"
    }
}

private const val DIFF_DOWN =
    "📡 The channel to the app is down — /diff needs the conversation's snapshot."

private const val DIFF_REPLY_CAP = 3500
private const val BYTES_K = 1024L
private const val SID_TAIL = 8

/** The tap's toast — best-effort by design (Python's bare except; the action itself already ran).
 *  [text] is the toast's honest words when the tap promises something (the ⏸️ park's ack). */
@Suppress("TooGenericExceptionCaught") // Python's bare except: a failed toast never fails the tap
private suspend fun answerCallback(api: TgApi, callbackId: String, text: String? = null) {
    try {
        // M2: the toast's own budget — a dead Telegram costs 2 s, never the
        // request's 35 s, and the tap's action has already run.
        val sent = Kap {
            api.call(
                "answerCallbackQuery",
                buildJsonObject {
                    put("callback_query_id", callbackId)
                    if (text != null) put("text", text)
                },
            )
        }.timeout(Timeout(TOAST_BUDGET), null).evalGraph()
        if (sent == null) logger.warn { "answerCallbackQuery exceeded $TOAST_BUDGET (the tap's action still ran)" }
    } catch (e: CancellationException) {
        throw e // cancellation is not a toast failure — the cancelled job keeps cancelling
    } catch (e: Exception) {
        logger.warn(e) { "answerCallbackQuery failed (the tap's action still ran): ${e.message}" }
    }
}

/** M2's toast budget: the tap's feedback must never hold the single poller. */
private val TOAST_BUDGET = 2.seconds

/** stopAll's answer → how many runs it stopped (the ladder's step-1 evidence). */
