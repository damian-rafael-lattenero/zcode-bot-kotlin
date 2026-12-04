package dev.lattenero.bot.channel

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The BUTTONS — Python's inline keyboards, pure JSON builders (R5's
 * producers) and the callback table (R5's `callbacks.py`, the subset the
 * eight commands own). callback_data ≤ 64 BYTES (Telegram's hard limit,
 * Python's `callback_data_valid`): `t:<sid>` is the worst case at 43.
 *
 * The design system (the owner's words, 29/10): task rows green 🟢,
 * subagent rows blue 🔵 with ▶️ running / ⏹️ stopped. A tap re-binds via
 * the SAME /task bind machinery (callback → command text → [BotCommands.handle]).
 */
@Suppress("TooManyFunctions") // one builder per command's keyboard — the vocabulary IS the object
object Keyboards {

    /** One button row — Python's {"text": …, "callback_data": …}. */
    fun button(text: String, callbackData: String): JsonObject = buildJsonObject {
        put("text", text)
        put("callback_data", callbackData)
    }

    /**
     * The owner's 👍/👎 row under the seal's LAST digest page (audit: the
     * first preference data). The callback carries the conversation's sid —
     * the producer resolves the sealed turn id (it keeps the seal marks) —
     * and stays under the 64-byte limit: `fb:up:<sid>` at 43 bytes worst case.
     */
    fun feedbackRow(sid: String): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    add(button("👍", "fb:up:$sid"))
                    add(button("👎", "fb:dn:$sid"))
                },
            )
        }
    }

    /**
     * A URL button (Telegram's own shape): the tap OPENS the link in the
     * user's browser — no callback, nothing for the bot to answer.
     */
    fun urlButton(text: String, url: String): JsonObject = buildJsonObject {
        put("text", text)
        put("url", url)
    }

    /**
     * /tasks's keyboard: one green row per conversation (Python's
     * button_of: stamp + n + title[:34], callback `t:<sid>`), then the
     * blue 🔵 subagent rows — ALWAYS visible (the owner's 2/11 law: the
     * list is tasks AND subagents, tap-selectable): the live dispatch
     * lanes first, then the store's FRESH running sessions
     * (stream-independent; a stale row is a dead agent and stays out —
     * the owner's 3/11). Each row is its OWN array — Telegram's
     * inline_keyboard is an array of rows.
     */
    fun tasksKeyboard(
        rows: List<TaskRow>,
        running: Set<String>,
        activeSid: String?,
        subagents: List<ToolLive>,
        dbRunning: List<RunningSubagent> = emptyList(),
        nowMs: Long = 0,
    ): JsonObject? {
        // The store's rows obey the SAME freshness law /subagents learned
        // (the owner's 3/11: two «MISSION:» ghosts of a killed batch rode
        // every /tasks as blue buttons). A stale row is a dead agent the
        // store never closed — its only home is /subagents «inactivos»,
        // never a task list: silence beats a ghost.
        val freshRows = dbRunning.filter { dbRunningFresh(it, nowMs) }
        if (rows.isEmpty() && subagents.isEmpty() && freshRows.isEmpty()) return null
        return buildJsonObject {
            putJsonArray("inline_keyboard") {
                rows.forEachIndexed { i, t ->
                    add(
                        buildJsonArray {
                            add(
                                button(
                                    text = taskButtonLabel(t, i + 1, t.sid in running, t.sid == activeSid),
                                    callbackData = "t:${t.sid}",
                                ),
                            )
                        },
                    )
                }
                subagents.forEach { lane ->
                    add(
                        buildJsonArray {
                            add(button(subagentLabel(lane), "sn:${lane.toolId.takeLast(LANE_TAIL)}"))
                            // the ⏹️ stops the child's generation (sst:) —
                            // only an OPEN lane earns it
                            if (lane.status == null) add(button(STOP_BUTTON, "sst:${lane.toolId.takeLast(LANE_TAIL)}"))
                        },
                    )
                }
                // the store's FRESH running sessions — visible even when the
                // bus died before their lane streamed; the row is alive, so
                // it carries its ⏹️ (the stop of a dead child is decoration)
                freshRows.forEach { r ->
                    add(
                        buildJsonArray {
                            val tail = r.sid.takeLast(LANE_TAIL)
                            val label = r.title.takeIf { it.isNotBlank() }?.take(TITLE_CAP) ?: tail
                            add(button("$SUBAGENT_MARK $label ${dbRunningMark(r, nowMs)}", "sn:$tail"))
                            add(button(STOP_BUTTON, "sst:$tail"))
                        },
                    )
                }
            }
        }
    }

    /** Python's stamp vocabulary on the green row — «I want the two emojis» [translated] when they co-occur. */
    internal fun taskButtonLabel(t: TaskRow, n: Int, running: Boolean, active: Boolean): String {
        val marks = buildString {
            append(TASK_MARK)
            if (running) append(" $MARK_RUNNING")
            if (active) append(" $MARK_ACTIVE")
        }
        val title = t.title.takeIf { it.isNotEmpty() } ?: t.sid.takeLast(BotCommands.SID_TAIL)
        return "$marks $n · ${title.take(TITLE_CAP)}"
    }

    /**
     * A store row's ALIVE verdict — the ONE freshness law shared by the
     * ▶️/⏸️ mark, the ⏹️ button's presence and the stop resolution's own
     * gate (SubagentStop): a row untouched this long IS the ghost it
     * renders as, and nothing alive ever stops it.
     */
    internal fun dbRunningFresh(r: RunningSubagent, nowMs: Long): Boolean =
        r.lastMs <= 0 || (nowMs - r.lastMs) / MINUTE_MS < SUB_STALE_MIN

    /** The same law as the mark: ▶️ fresh, ⏸️ Xm ago the ghost. */
    internal fun dbRunningMark(r: RunningSubagent, nowMs: Long): String =
        if (dbRunningFresh(r, nowMs)) "▶️" else "⏸️ ${(nowMs - r.lastMs) / MINUTE_MS}m ago"

    /** The blue lane: ▶️ while open, ⏹️ once closed (the owner's exact marks). */
    internal fun subagentLabel(lane: ToolLive): String {
        val mark = if (lane.status == null) MARK_RUNNING_LANE else MARK_STOPPED_LANE
        return "$SUBAGENT_MARK ${subagentName(lane)} $mark"
    }

    /**
     * The subagent's REAL name — what the owner named it at spawn: the
     * dispatch input's `description`, falling back to the event's own title
     * (only when it says more than the bare tool name), then the tool name.
     * The 30/10 complaint: the buttons said «bash, bash, read, read».
     */
    internal fun subagentName(lane: ToolLive): String =
        (lane.input?.get("description") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.take(TITLE_CAP)?.takeIf { it.isNotBlank() }
            ?: lane.title?.takeIf { it.isNotBlank() && it != lane.name }
            ?: lane.name

    /**
     * The FULL name — the detail card's whole point (the 2/11 complaint:
     * the spawn descriptions are very long and the row label caps at
     * TITLE_CAP). The same fallback ladder as subagentName, uncapped.
     */
    internal fun subagentFullName(lane: ToolLive): String =
        (lane.input?.get("description") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() }
            ?: lane.title?.takeIf { it.isNotBlank() && it != lane.name }
            ?: lane.name

    /**
     * The detail card's body (the sn: tap): the row's own marks, the
     * UNCAPPED name, one honest status line. Raw text — the caller escapes
     * it for the message body.
     */
    internal fun subagentDetailText(lane: ToolLive, nowMs: Long): String =
        "$SUBAGENT_MARK «${subagentFullName(lane)}»\n" + if (lane.status == null) {
            "⏳ alive for ${(nowMs - lane.openedAtMs) / MINUTE_MS}m"
        } else {
            "💀 ended"
        }

    /** The store row's detail body — the full title + the frozen-ghost honesty. */
    internal fun dbRowDetailText(r: RunningSubagent, nowMs: Long): String =
        "$SUBAGENT_MARK «${r.title.ifBlank { r.sid.takeLast(LANE_TAIL) }}»\n" + if (dbRunningFresh(r, nowMs)) {
            "▶️ running"
        } else {
            "⏸️ ${(nowMs - r.lastMs) / MINUTE_MS}m ago — probably ended"
        }

    /**
     * The detail card's action row: attach · order · stop, built FRESH at
     * tap time — a dead agent earns no buttons and its card stays a pure
     * memory (reading the full name survives the agent; ordering into its
     * dead inbox never resurrects it — the honest law).
     */
    fun subagentDetailKeyboard(alive: Boolean, tail: String): JsonObject? =
        if (!alive) {
            null
        } else {
            buildJsonObject {
                putJsonArray("inline_keyboard") {
                    add(
                        buildJsonArray {
                            add(button("👁 attach", "sa:$tail"))
                            add(button("✍️ order", "so:$tail"))
                            add(button(STOP_BUTTON, "sst:$tail"))
                        },
                    )
                }
            }
        }

    /**
     * /subagents' ACTIVE view keyboard: one row per open dispatch lane —
     * the name tap (`sn:`) opens the DETAIL CARD (the full uncapped name
     * + the attach/order/stop row, rendered fresh at tap time; the row
     * label caps at TITLE_CAP and the spawn descriptions are very long),
     * the ✍️ `so:` tap ARMS the next free text as an ORDER direct to it,
     * the 🌙 `bgc:` tap demotes THAT agent to the background (it keeps
     * running; the result still arrives at seal), and the ⏹️ `sst:` tap
     * stops the child's generation live — then the view-switch row. The
     * «inactive» view stays text-only: ended sessions have no stream to
     * attach to, no ear to hear an order, nothing left to stop.
     */
    fun subagentsKeyboard(
        lanes: List<ToolLive>,
        dbRunning: List<RunningSubagent> = emptyList(),
        inactiveView: Boolean,
        nowMs: Long = 0,
    ): JsonObject = buildJsonObject {
        // THE ACTIVE VIEW SPEAKS ONLY WHAT RUNS NOW (owner, 2/11 22:38:
        // «there are way too many buttons… agents that are not running
        // right now» [translated]). The store never closes a KILLED agent's row, so a
        // 432-minute-old row rendered as a ⏸️ button that could do nothing;
        // it belongs to «inactive», not here.
        val fresh = dbRunning.filter { dbRunningFresh(it, nowMs) }
        val storedSids = fresh.map { it.sid }.toSet()
        // ONE ROW PER AGENT: a lane whose child already has a store row is
        // the SAME agent twice (the owner's two drill rows). The store row
        // wins — its sid is what ✍️/⏹️ can actually address; an open lane
        // with no agentId has no address at all (its ✍️ was the dead
        // «old fork» button). With the store silent, the lanes are the
        // ONLY witness and all of them speak (the bus-can-die law).
        val laneOnly = if (fresh.isEmpty()) {
            lanes
        } else {
            lanes.filter { lane ->
                lane.status != null || // a closed lane is the memory row, never a duplicate
                    (lane.subagentAgentId?.let { "${BotCommands.SUBAGENT_SESSION_PREFIX}$it" }
                        ?.let { it !in storedSids } ?: false)
            }
        }
        putJsonArray("inline_keyboard") {
            laneOnly.forEach { lane ->
                add(
                    buildJsonArray {
                        add(button(subagentLabel(lane), "sn:${lane.toolId.takeLast(LANE_TAIL)}"))
                        // the ✍️ arms the next free text as an ORDER — only
                        // an OPEN lane earns it (the pulse gate would refuse
                        // a dead one; a dead-end button is decoration)
                        if (lane.status == null) add(button("✍️", "so:${lane.toolId.takeLast(LANE_TAIL)}"))
                        // the 🌙 demotes THIS agent to the background (bgc:) —
                        // only an OPEN lane earns it (an ended child has
                        // nothing left to demote)
                        if (lane.status == null) {
                            add(
                                button(
                                    "$BG_MARK ${subagentName(lane).take(TITLE_CAP)}",
                                    "bgc:${lane.toolId.takeLast(LANE_TAIL)}",
                                ),
                            )
                        }
                        // the ⏹️ stops the child's generation live (sst:) —
                        // only an OPEN lane earns it
                        if (lane.status == null) add(button(STOP_BUTTON, "sst:${lane.toolId.takeLast(LANE_TAIL)}"))
                    },
                )
            }
            // the store's FRESH running sessions — visible even when the bus
            // died before their lane streamed (each sid tail IS the address)
            fresh.forEach { r ->
                add(
                    buildJsonArray {
                        val label = r.title.takeIf { it.isNotBlank() }?.take(TITLE_CAP) ?: r.sid.takeLast(LANE_TAIL)
                        val tail = r.sid.takeLast(LANE_TAIL)
                        add(button("$SUBAGENT_MARK $label ${dbRunningMark(r, nowMs)}", "sn:$tail"))
                        // every rendered row IS running now: it earns both actions
                        add(button("✍️", "so:$tail"))
                        add(button(STOP_BUTTON, "sst:$tail"))
                    },
                )
            }
            add(
                buildJsonArray {
                    if (inactiveView) add(button("▶️ active", "saa:")) else add(button("⏹️ inactive", "sao:"))
                },
            )
        }
    }

    /**
     * The ⚡/⏳ question's row (the owner's law, 2/11 23:12: «I want it to
     * ask me push or queue» [translated]): a busy child is never cut or queued by
     * our own judgment — ONE tap decides, and the pending text flies then.
     */
    fun pushOrQueue(): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    add(button("⚡ Push", "odp:1"))
                    add(button("⏳ Queue", "odq:1"))
                },
            )
        }
    }

    /**
     * 2026-11-04, THE ONE-TAP LAW — /deploy's target row IS the deploy:
     * bot / fork / whatsapp / brain / all, one row, no confirm half (the
     * tap fires the door and the flow strips THIS keyboard from the card).
     * The wiring intercepts `dep:` taps BEFORE the callback fallback — the
     * sst: law: a stray data must never ride to the agent as the owner's
     * own words. The owner's rename, 10/11: with three targets the last
     * row is «All», not «Both» (dep:all; dep:both still answers —
     * stale cards). 15/11: 🧠 brain joins (the RAG/memory server's own
     * deploy, the deploy-all wave's 2/4 leg).
     */
    fun deployTargets(): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    add(button("🤖 Bot Kotlin", "dep:bot"))
                    add(button("🍴 ZCode Fork", "dep:fork"))
                    add(button("📱 WhatsApp", "dep:whatsapp"))
                    add(button("🧠 Brain", "dep:brain"))
                    add(button("🚀 All", "dep:all"))
                },
            )
        }
    }

    /** Python's exact ☢️ confirmation row (handlers_system._cmd_nuclear) — ONE row, both buttons. */
    fun nuclearConfirm(): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    add(button("☢️ Confirm", "nuc:go"))
                    add(button("🙅 Cancel", "nuc:no"))
                },
            )
        }
    }

    /** /stop's hard half: one row, the 💀 vocabulary of the go line. */
    fun stopConfirm(): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    add(button("💀 Stop EVERYTHING", "stop:go"))
                },
            )
        }
    }

    /**
     * The F17 question (the owner's words, 30/10: «it must ask me
     * interrupt or queue» [translated]) — the parked text is ALREADY in the queue:
     * ⚡ hard-steers THAT text into the running turn with the fork's native
     * interrupt (the current step is cut; an old fork falls back to cutting
     * the turn, the drain then fires the text by itself), ⏳ IS ZCode's
     * enqueue (the owner's 18/11 law): a soft steer — the text rides the
     * steer frame INTO the running turn and is injected at the next tool
     * boundary (the current execution's end), never a command waiting for
     * the whole turn. BOTH taps carry the parked text's identity (sid +
     * updateId — the queue's own key) so a tap addresses THAT text and not
     * a stranger's. The question is an OFFER, never a gate: no tap and the
     * drain still fires it at turn end.
     */
    fun interruptQuestion(sid: String, updateId: Long): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    add(button("⚡ Push and interrupt", "intr:$sid:$updateId"))
                    add(button("⏳ Queue (soft steer)", "qgo:$sid:$updateId"))
                },
            )
        }
    }

    /**
     * THE LIVE CARD's keyboard while a turn runs: ONE 🌙 row per open
     * dispatch lane (`bgc:<toolId tail>`), and that is ALL — backgrounding
     * is a per-command/tool/agent action, so the card never renders a
     * whole-turn demote (the `bgd:` tap survives only for cards already on
     * the phone). A lane tap demotes that ONE Agent tool call while the
     * rest of the turn stays in the foreground; it keeps running and still
     * delivers its result at seal. THE DEAD-TARGET LAW: only OPEN lanes
     * earn a row (the caller passes dispatch lanes, open by definition;
     * the status gate is the defensive second lock). Blank sid = no card =
     * no keyboard at all, and no open lanes = no keyboard at all (an empty
     * keyboard is decoration, not an honest tap surface). Every data rides
     * the shared LANE_TAIL law, well under 64 bytes.
     */
    fun liveCard(sid: String, lanes: List<ToolLive>): JsonObject? {
        val open = lanes.filter { it.status == null }
        if (sid.isBlank() || open.isEmpty()) return null
        return buildJsonObject {
            putJsonArray("inline_keyboard") {
                open.forEach { lane ->
                    add(
                        buildJsonArray {
                            add(
                                button(
                                    "$BG_MARK ${subagentName(lane).take(TITLE_CAP)}",
                                    "bgc:${lane.toolId.takeLast(LANE_TAIL)}",
                                ),
                            )
                        },
                    )
                }
            }
        }
    }

    /**
     * /verbosity's PICKER (the owner's knob, 30/10): one row per level —
     * the current one wears ✅ — tap = set. `vb:<level>` worst case ≈ 12
     * bytes — Telegram's 64-byte law never even breathes.
     */
    fun verbosityPicker(current: FeedVerbosity): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            FeedVerbosity.entries.forEach { level ->
                add(
                    buildJsonArray {
                        add(button(verbosityLabel(level, level == current), "vb:${level.name.lowercase()}"))
                    },
                )
            }
        }
    }

    /** The picker's one label: the level's word + its meaning, the current one marked. */
    fun verbosityLabel(level: FeedVerbosity, current: Boolean): String {
        val word = when (level) {
            FeedVerbosity.SUMMARY -> "🔈 summary — only the sign and the answer"
            FeedVerbosity.NORMAL -> "🔉 normal — CoT blocks + tool closes"
            FeedVerbosity.VERBOSE -> "🔊 verbose — everything, live"
        }
        return if (current) "✅ $word" else word
    }

    /**
     * A collapsed CoT block's ONE button (the tap-expand-in-place, 2/11):
     * the registry id rides the data (`cb:<id>` — a few bytes, the 64-byte
     * law never even breathes); the label names the ACTION (open it / fold
     * it back).
     */
    fun cotToggle(registryId: Int, expanded: Boolean): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    add(
                        if (expanded) {
                            button("🙈 fold", "cb:$registryId")
                        } else {
                            button("📖 read", "cb:$registryId")
                        },
                    )
                },
            )
        }
    }

    /**
     * /subagents's ONE view-switch button: the active view offers
     * «inactivos» (`sao:` — today's ended subagents), the inactive view
     * offers the way back, «activos» (`saa:`). Both datas are fixed 4-byte
     * strings — Telegram's 64-byte law never even breathes.
     */
    fun subagentsViewButtons(inactiveView: Boolean): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(
                buildJsonArray {
                    if (inactiveView) {
                        add(button("▶️ active", "saa:"))
                    } else {
                        add(button("⏹️ inactive", "sao:"))
                    }
                },
            )
        }
    }

    /**
     * A COLLAPSED tool output's one door (the owner, 3/11: «bash outputs
     * compressed into a single button» [translated]): the registry id rides the data
     * (`bp:<id>:0`), a few bytes — the 64-byte law never breathes.
     */
    fun boxOpen(registryId: Int): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(buildJsonArray { add(button("📜 View output", "bp:$registryId:0")) })
        }
    }

    /**
     * The OPENED output's navigator: one numbered button per page in rows
     * of [PAGES_PER_ROW] (▸ marks the page in view), then the way back
     * (`bf:<id>`). Every page of the output is one tap away — never one
     * wall of text in the chat.
     */
    fun boxPages(registryId: Int, index: Int, count: Int): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            val rows = (0 until count).chunked(PAGES_PER_ROW)
            for (row in rows) {
                add(
                    buildJsonArray {
                        for (i in row) {
                            val label = if (i == index) "▸${i + 1}" else "${i + 1}"
                            add(button(label, "bp:$registryId:$i"))
                        }
                    },
                )
            }
            add(buildJsonArray { add(button("🔙 Close", "bf:$registryId")) })
        }
    }

    private const val PAGES_PER_ROW = 5

    /**
     * THE 📸 DOOR (the owner, 25/11: a PNG on demand for any structured
     * text). The shot itself lives server-side ([PngShots]); the data
     * carries its id — six bytes, far under the 64-byte law.
     */
    fun pngRow(registryId: Int, label: String = PNG_LABEL): JsonObject = button(label, "png:$registryId")

    /**
     * Any keyboard plus the 📸 row: the existing rows keep their order and
     * the image door lands LAST. A null markup becomes the one-row keyboard —
     * the shot is present, so the answer always carries a keyboard.
     */
    fun withPng(markup: JsonObject?, registryId: Int, label: String = PNG_LABEL): JsonObject =
        withPngRows(markup, listOf(label to registryId))!!

    /**
     * One 📸 row per shot, in order: a shell box earns TWO doors (the owner,
     * 25/11) — the INPUT command and the OUTPUT it printed. With no base and
     * no shot the answer is NULL: a box with nothing to tap wears no keyboard
     * at all (the owner, 26/11: nothing that is not an image is shown).
     */
    fun withPngRows(markup: JsonObject?, shots: List<Pair<String, Int>>): JsonObject? {
        val rows = markup?.get("inline_keyboard") as? JsonArray ?: JsonArray(emptyList())
        if (rows.isEmpty() && shots.isEmpty()) return null
        return buildJsonObject {
            putJsonArray("inline_keyboard") {
                rows.forEach { add(it) }
                shots.forEach { (label, id) -> add(buildJsonArray { add(pngRow(id, label)) }) }
            }
        }
    }

    /** The plain door's label: the image is the message's structured text. */
    const val PNG_LABEL: String = "📸 PNG"

    /** The BOX's OUTPUT door (the owner, 25/11): the image is what the run printed. */
    const val PNG_OUTPUT_LABEL: String = "📸 PNG output"

    /** The BOX's INPUT door: the image is the command itself. */
    const val PNG_COMMAND_LABEL: String = "📸 PNG command"

    /** A DIFF's two doors (the owner, 4/12): the same hunk, two ways to read it. */
    const val PNG_SIDE_LABEL: String = "📸 Side by side"
    const val PNG_UNIFIED_LABEL: String = "📸 Unified"

    /**
     * THE FILE VIEWER's doors (the owner, 5/11): a WRITE/EDIT close's one
     * button reads the file FRESH AT TAP TIME — `fvm:<id>`; the opened
     * viewer's pages navigate with the same numbered-row idiom the boxes
     * use (`fvp:<id>:<page>`), plus the way back that re-opens page 1
     * (a re-read, like every page tap — the freshness is the law).
     */
    fun fileOpen(registryId: Int): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(buildJsonArray { add(button("📄 full file", "fvm:$registryId")) })
        }
    }

    fun filePages(registryId: Int, index: Int, count: Int): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            val rows = (0 until count).chunked(PAGES_PER_ROW)
            for (row in rows) {
                add(
                    buildJsonArray {
                        for (i in row) {
                            val label = if (i == index) "▸${i + 1}" else "${i + 1}"
                            add(button(label, "fvp:$registryId:$i"))
                        }
                    },
                )
            }
            if (count > 1) add(buildJsonArray { add(button("📄 start", "fvp:$registryId:0")) })
        }
    }

    /**
     * /queue's rows: one per parked text, 🚀 launch + 🗑 discard on the
     * same row (the owner decides per text, not per queue). The preview
     * is one line, capped; `ql:tg-<updateId>` worst case ≈ 20 bytes —
     * far under Telegram's 64.
     */
    fun queueKeyboard(entries: List<QueuedText>): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            entries.take(QUEUE_ROWS_CAP).forEach { item ->
                val preview = item.text.take(PREVIEW_CAP).replace('\n', ' ')
                add(
                    buildJsonArray {
                        add(button("🚀 «$preview»", "ql:${item.messageId}"))
                        add(button("🗑", "qd:${item.messageId}"))
                    },
                )
            }
        }
    }

    /**
     * Python's callback_text (R5's table, our subset): callback_data →
     * the text the owner «typed». Default: the data itself as free text
     * (the historical behavior — unknown buttons stay owner words).
     * Python guarded `t:` with a «ses…» suffix check; we own BOTH the
     * producer and the reader of these datas, so any `t:` rest rebinds.
     */
    fun callbackText(data: String): String = when (data) {
        "nuc:go" -> "/nuclear go"
        "nuc:no" -> "/nuclear no"
        "stop:go" -> "/stop go"
        else -> when {
            data.startsWith("t:") -> "/task @${data.substring(2)}"
            data.startsWith("sa:") -> "/subagents"
            data.length > CALLBACK_TEXT_CAP -> data.take(CALLBACK_TEXT_CAP)
            else -> data
        }
    }

    /** Telegram's 64-BYTE limit on callback_data (Python's callback_data_valid). */
    fun callbackDataValid(data: String): Boolean =
        data.isNotEmpty() && data.toByteArray().size <= CALLBACK_BYTES && !data.any { it.isWhitespace() }

    private const val TASK_MARK = "🟢"
    private const val SUBAGENT_MARK = "🔵"
    private const val MARK_RUNNING = "🔄"
    private const val MARK_ACTIVE = "🎯"
    private const val MARK_RUNNING_LANE = "▶️"
    private const val MARK_STOPPED_LANE = "⏹️"

    /** The stop tap's own button — the ⏹️ beside the ▶️/✍️, the action it names. */
    private const val STOP_BUTTON = "⏹️"

    /** The background demote's mark — the per-lane 🌙 rows only (no turn row). */
    private const val BG_MARK = "🌙"

    private const val TITLE_CAP = 34

    /** A store row untouched this long renders ⏸️ (a killed agent's ghost), not ▶️. */
    internal const val SUB_STALE_MIN = 15L
    private const val MINUTE_MS = 60_000L
    internal const val LANE_TAIL = 16
    private const val CALLBACK_BYTES = 64
    private const val CALLBACK_TEXT_CAP = 64
    private const val PREVIEW_CAP = 24
    private const val QUEUE_ROWS_CAP = 8
}

/** A command's answer: the words plus, when it carries choices, the inline keyboard. */
data class BotReply(
    val text: String,
    val markup: JsonObject? = null,
    /**
     * THE OPEN MENU MARK (the mirror): present when THIS reply is a
     * /mode or /plan_model_effort menu that should self-refresh on the
     * fork's config_option_update (the wiring registers the born message
     * id). Null = an ordinary reply — never mirrored, never edited.
     */
    val mirror: MenuMirror.Mark? = null,
    /**
     * THE RICH BODY (24/11): the same answer as Bot API 10.1 rich HTML —
     * a native table, when the reply IS a data grid. Null = the plain
     * [text] is the whole answer. [text] stays the fallback: if the rich
     * send is rejected the phone gets the plain words, never raw tags.
     */
    val rich: String? = null,
)
