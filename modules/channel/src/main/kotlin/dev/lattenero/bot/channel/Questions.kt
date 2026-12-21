package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText
import kap.Behavior
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The respond-frame kind ids the fork's wire uses — one home (no loose strings). */
private object QuestionKindId {
    const val PERMISSION = "permission"
    const val PLAN = "plan"
}

/**
 * THE QUESTION, end to end (the owner's phone answers everything — 30/10;
 * the AskUserQuestion cards were DELETED 20/12 — the owner's order: the
 * model's clarifying questions are noise on the phone, answered on the
 * desktop): the stream carries `permission_request` / `elicitation_request`
 * events; the card renders «🔐/❓ waiting» and the turn hangs forever. This
 * file closes the loop:
 *
 * 1. [parseQuestionEvent] reads the REAL event shapes the fork emits:
 *    ZCodePermissionRequest (options with optionId+name+response) and the
 *    plan approval (schema.interaction "plan_approval"). Every OTHER
 *    elicitation_request (the model's AskUserQuestion questionnaire) parses
 *    to null — the bot never mirrors it to the phone.
 * 2. [QuestionBoard.onStreamEvent] registers the question under a SHORT
 *    generated id (the 64-byte callback_data law: the requestId can be
 *    arbitrarily long — the board keys the taps, like the queue's pattern),
 *    renders the DEDICATED MESSAGE (never the card, NEVER gated by
 *    verbosity — a question must reach the owner even in summary mode) and
 *    sends it through the injected seam, remembering the message id.
 * 3. The tap (`qa:<sid>:<i>`) answers the question: the respond frame flies
 *    to the SAME service API the desktop calls (the ACK edits the message
 *    honestly; a double tap or a stale question fails with the fork's own
 *    error — never a silent tap).
 *
 * The registry survives a restart ([QuestionBoardStore], injected — the
 * daemon owns the FILE, this module never touches java.io): the old cards
 * keep working and the fork's re-announcements dedupe into them — never a
 * dead card, never a misrouted tap.
 */

/** One answer choice. Permission options carry the event's own `response` — echoed back verbatim. */
data class QuestionOption(
    /** permission: the event's optionId; plan: the synthetic approve/decline id. */
    val optionId: String,
    val label: String,
    /** permission only: the option's response object ({decision, …}) — the client's echo. */
    val response: JsonObject? = null,
    /** The ❌ mark: the fork's deny option or a deny decision. */
    val isDeny: Boolean = false,
)

/**
 * One pending question parsed from the stream. [kind] is the fork's respond
 * kind: "permission" (a tool approval) | "plan" (ExitPlanMode — the approval
 * rides the elicitation door). [mid] is the Telegram message that carries
 * the buttons (0 = not sent / send seam declined).
 */
data class PendingQuestion(
    val taskId: String,
    val requestId: String,
    val kind: String,
    /** The message's head — «🔐 Permiso solicitado» / the plan's title. */
    val header: String,
    /** The question's body text (the description / the plan's message). */
    val title: String,
    val options: List<QuestionOption>,
    /** plan approval's plan text, clipped at render. */
    val plan: String? = null,
    val mid: Long = 0,
    /**
     * THE TASK'S OWN TITLE (14/11, the any-task law): a question may arrive
     * from a conversation the owner is NOT reading — the card must say
     * which one it is. null = unknown (the stream event carries no title;
     * the watcher's index pass fills it).
     */
    val taskTitle: String? = null,
    /**
     * THE SUBAGENT'S ORIGIN (the fork's delegating broker: `origin.kind =
     * "subagent"` rewrites the child's blocking request onto the PARENT
     * session) — «agentType · description», so the owner knows the question
     * comes from a dispatch lane, not from the main agent.
     */
    val originLabel: String? = null,
)

/**
 * Pure: the stream event → the question, or null (not a question / no
 * requestId / the model's AskUserQuestion questionnaire — deleted 20/12,
 * the owner's order: only permission approvals and plan approvals reach
 * the phone). Reads the shapes the fork itself emits: ZCodePermissionRequest
 * (options with optionId+name+response) and plan approval by
 * schema.interaction.
 */
@Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount") // one branch per wire shape — the parser's own map
internal fun parseQuestionEvent(event: JsonObject): PendingQuestion? {
    val type = event.str("type") ?: return null
    val requestId = event.str("requestId")?.takeIf { it.isNotEmpty() } ?: return null
    val taskId = event.str("taskId") ?: return null
    val origin = originLabelOf(event)
    return when (type) {
        "permission_request" -> {
            val raw = event["options"] as? JsonArray
            val options = raw.orEmpty()
                .mapNotNull { it as? JsonObject }
                .mapNotNull { option ->
                    val id = option.str("optionId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val response = option.obj("response")
                    QuestionOption(
                        optionId = id,
                        label = option.str("name")?.takeIf { it.isNotBlank() } ?: id,
                        response = response,
                        isDeny = response?.str("decision") == "deny" || id == "deny",
                    )
                }
                .take(QuestionBoard.QUESTION_OPTIONS_CAP)
            // an event with no options: the honest synthetic pair (the same
            // allow/deny the fork's own deny command answers with)
            val opts = options.ifEmpty {
                listOf(
                    QuestionOption("allow", "Permitir", response = buildJsonObject { put("decision", "allow") }),
                    QuestionOption(
                        "deny",
                        "Denegar",
                        response = buildJsonObject { put("decision", "deny") },
                        isDeny = true,
                    ),
                )
            }
            PendingQuestion(
                taskId = taskId,
                requestId = requestId,
                kind = "permission",
                header = "🔐 Permiso solicitado",
                title = event.str("description")?.takeIf { it.isNotBlank() }
                    ?: event.str("title")?.takeIf { it.isNotBlank() }
                    ?: "The agent asks for permission",
                options = opts,
                originLabel = origin,
            )
        }

        "elicitation_request" -> {
            val schema = event.obj("schema")
            if (schema?.str("interaction") == "plan_approval") {
                PendingQuestion(
                    taskId = taskId,
                    requestId = requestId,
                    kind = "plan",
                    header = "📋 Plan to approve",
                    title = event.str("message")?.takeIf { it.isNotBlank() } ?: "Approve this plan?",
                    options = listOf(
                        QuestionOption("approve", "✅ Approve the plan"),
                        QuestionOption("decline", "❌ Reject"),
                    ),
                    plan = schema.str("plan"),
                    originLabel = origin,
                )
            } else {
                // The model's AskUserQuestion questionnaire is NOT mirrored
                // to the phone — deleted 20/12 (the owner's order).
                return null
            }
        }

        else -> null
    }
}

/**
 * The fork's `origin` when a SUBAGENT asked (the delegating broker's
 * metadata): «agentType · description» — a small, honest tag for the card.
 * Any other origin shape (absent, a future kind) = null (the additive law).
 */
private fun originLabelOf(event: JsonObject): String? {
    val origin = event.obj("origin")?.takeIf { it.str("kind") == "subagent" } ?: return null
    val type = origin.str("agentType")?.takeIf { it.isNotBlank() }
    val description = origin.str("description")?.takeIf { it.isNotBlank() }
    return listOfNotNull(type, description).joinToString(" · ").ifBlank { null }
}

/**
 * The question message's TEXT — the dedicated message (never the card):
 * the head, WHICH conversation (the task title) and WHICH subagent (the
 * origin tag) asked, the body, the plan's verbatim clip. User-facing
 * English.
 */
internal fun questionText(q: PendingQuestion): String = buildString {
    append("<b>").append(PyText.esc(q.header)).append("</b>")
    q.taskTitle?.takeIf { it.isNotBlank() }?.let { title ->
        append("\n<i>📋 ").append(PyText.esc(PyText.take(title, QuestionBoard.QUESTION_TASK_CP))).append("</i>")
    }
    q.originLabel?.takeIf { it.isNotBlank() }?.let { label ->
        append("\n<i>🤖 subagent: ")
            .append(PyText.esc(PyText.take(label, QuestionBoard.QUESTION_ORIGIN_CP)))
            .append("</i>")
    }
    append("\n").append(PyText.esc(q.title))
    q.plan?.takeIf { it.isNotBlank() }?.let { plan ->
        append("\n\n<blockquote>").append(PyText.esc(PyText.take(plan, QuestionBoard.QUESTION_PLAN_CP)))
        if (PyText.cpLength(plan) > QuestionBoard.QUESTION_PLAN_CP) append(" …")
        append("</blockquote>")
    }
}

/**
 * The tap's keyboard: one button per option (`qa:<sid>:<i>` — the short id
 * keeps the 64-byte law asleep), permission rows pre-marked ✅/❌ (the
 * plan's labels carry their own marks). Only permission and plan approvals
 * arrive here — the AskUserQuestion cards were deleted 20/12.
 */
fun questionKeyboard(shortId: String, q: PendingQuestion): JsonObject = buildJsonObject {
    put("inline_keyboard", buildQuestionRows(shortId, q))
}

private fun buildQuestionRows(shortId: String, q: PendingQuestion): JsonArray {
    val rows = buildJsonArray {
        q.options.forEachIndexed { i, option ->
            val mark = when {
                q.kind != QuestionKindId.PERMISSION -> ""
                option.isDeny -> "❌ "
                else -> "✅ "
            }
            add(
                buildJsonArray {
                    add(
                        Keyboards.button(
                            "$mark${option.label.take(QuestionBoard.QUESTION_LABEL_CAP)}",
                            "qa:$shortId:$i",
                        ),
                    )
                },
            )
        }
    }
    return rows
}

/**
 * THE PLAN'S APPROVE PAYLOAD — measured live 24/11: the owner tapped
 * «✅ Aprobar el plan» and the CLI resolved `decision: deny` +
 * `plan_exit_denied`, leaving the plan on standby. The fork reads the plan
 * answer OUT of `content` (interaction-broker's normalizePlanApprovalAnswer:
 * `answers[question] ?? answer_0 ?? answer`) and a bare `action: "accept"`
 * with no content normalizes to an EMPTY answer — which the same function
 * maps to a DENY. The singular `answer` key is the fork's documented
 * one-question fallback, so one key is enough.
 */
val PLAN_APPROVAL_ACCEPT_CONTENT: JsonObject = buildJsonObject { put("answer", "approve") }

/**
 * The pending questions' registry — the short-id map (the queue's pattern:
 * a short generated key stands in for an unbounded wire id) + the two
 * effects (send the dedicated message, edit it with the outcome), both
 * injected so the suite pins the flow without a socket.
 */
@Suppress("TooManyFunctions")
class QuestionBoard(
    /** The dedicated question send — answers the message id (null = not sent). */
    private val sendQuestion: suspend (text: String, markup: JsonObject) -> Long? = { _, _ -> null },
    /** The honest seal's edit: the outcome replaces the question, the buttons die. */
    private val editQuestion: suspend (mid: Long, text: String, markup: JsonObject?) -> Unit = { _, _, _ -> },
    /** The persistence seam (null = the pure in-memory board — the suite's default). */
    private val store: QuestionBoardStore? = null,
) {

    /**
     * The board's whole mutable state, one immutable value: both registry maps
     * and the short-id counter travel together, so every decision (insert +
     * evict, remove + index, advance) is ONE atomic transform (the `decide`
     * step over kap's released `Behavior.getAndUpdate`). Effects (persist,
     * send, edit) run AFTER the transform, never under it.
     */
    private data class BoardState(
        val byShortId: LinkedHashMap<String, PendingQuestion> = LinkedHashMap(),
        val shortIdByRequestId: HashMap<String, String> = HashMap(),
        val nextId: Int = 0,
    )

    private val states = Behavior.of(BoardState())

    init {
        // THE RESTARTED BOARD (measured 4/11): the store's entries come back
        // EXACTLY as they left — the old card keeps its short id AND its
        // message id, its taps resolve through the EXISTING paths, and the
        // fork's re-announcement dedupes into it (the old card stays the
        // live one — never a second card, never a re-issued q1). A key that
        // does not parse only costs its counter seed; nextShortId's
        // collision loop keeps the ids unique regardless.
        store?.load()?.forEach { (sid, question) ->
            // an old AskUserQuestion card (deleted 20/12) is never re-armed
            if (question.kind != QuestionKindId.PERMISSION && question.kind != QuestionKindId.PLAN) {
                return@forEach
            }
            states.update { current ->
                current.copy(
                    byShortId = LinkedHashMap(current.byShortId).apply { put(sid, question) },
                    shortIdByRequestId = HashMap(current.shortIdByRequestId).apply {
                        put(question.requestId, sid)
                    },
                    nextId = maxOf(
                        current.nextId,
                        sid.removePrefix(SHORT_ID_PREFIX).toIntOrNull() ?: 0,
                    ),
                )
            }
        }
    }

    /**
     * The next short id — collision-free even against the LOADED entries (a
     * restart never re-issues q1). Pure: the seed travels in the state.
     */
    private fun nextShortId(state: BoardState): Pair<String, Int> {
        val candidateId = state.nextId + 1
        val candidate = "$SHORT_ID_PREFIX$candidateId"
        return if (candidate in state.byShortId) {
            nextShortId(state.copy(nextId = candidateId))
        } else {
            candidate to candidateId
        }
    }

    /** The disk shadow of every mutation — the write is the store's own (it degrades, never throws). */
    private fun persist() {
        store?.save(states.current.byShortId.toMap())
    }

    /**
     * The stream's entry: parse, dedupe by requestId (the fork's recovery
     * re-emits — a duplicate question must NOT re-message the owner),
     * register under a fresh short id, and send the dedicated message. The
     * send seam answers the message id → remembered for the resolve edit.
     * Returns the question when a NEW one went out (null = not a question
     * or already pending).
     */
    /** One insertion's outcome: the new short id + the cards the cap retired. */
    private class Registration(val shortId: String, val evicted: List<PendingQuestion>)

    /** The pure insert decision: dedupe by requestId, take the next short id, evict the overflow. */
    private fun register(state: BoardState, question: PendingQuestion): Pair<BoardState, Registration?> {
        if (question.requestId in state.shortIdByRequestId) return state to null
        val (shortId, nextId) = nextShortId(state)
        val inserted = state.copy(
            byShortId = LinkedHashMap(state.byShortId).apply { put(shortId, question) },
            shortIdByRequestId = HashMap(state.shortIdByRequestId).apply {
                put(question.requestId, shortId)
            },
            nextId = nextId,
        )
        val (bounded, evicted) = evictOverflow(inserted)
        return bounded to Registration(shortId, evicted)
    }

    /** The cap: the oldest entries leave both maps together, in one state. */
    private fun evictOverflow(state: BoardState): Pair<BoardState, List<PendingQuestion>> {
        val overflow = state.byShortId.size - REGISTRY_CAP
        if (overflow <= 0) return state to emptyList()
        val evictedIds = state.byShortId.keys.take(overflow)
        val evicted = evictedIds.mapNotNull { state.byShortId[it] }
        val kept = LinkedHashMap(state.byShortId).apply { evictedIds.forEach { remove(it) } }
        val index = HashMap(state.shortIdByRequestId).apply {
            evicted.forEach { remove(it.requestId) }
        }
        return state.copy(byShortId = kept, shortIdByRequestId = index) to evicted
    }

    @Suppress("ReturnCount") // the dedupe's guards ARE the law
    suspend fun onStreamEvent(frame: ServerFrame.StreamEvent, taskTitle: String? = null): PendingQuestion? {
        val parsed = parseQuestionEvent(frame.event)?.copy(taskTitle = taskTitle) ?: return null
        val registered = states.decide { state -> register(state, parsed) } ?: return null
        persist() // the insert + the evictions are committed BEFORE the send flies
        // THE EVICTION'S HONESTY (measured 4/11): a retired card keeps armed
        // buttons whose taps now answer «no longer pending» — a dead
        // button pretending to be live. The seal edit flies OUTSIDE the lock
        // (the decide law: decisions under the monitor, effects after).
        registered.evicted.forEach { q ->
            if (q.mid > 0) editQuestion(q.mid, EVICTION_TEXT, null)
        }
        val mid = sendQuestion(questionText(parsed), questionKeyboard(registered.shortId, parsed))
        if (mid != null && mid > 0) {
            states.update { state ->
                val current = state.byShortId[registered.shortId] ?: return@update state
                state.copy(
                    byShortId = LinkedHashMap(state.byShortId).apply {
                        put(registered.shortId, current.copy(mid = mid))
                    },
                )
            }
            persist() // the mid is part of the persisted state (the seal's edit target)
        }
        return parsed
    }

    /** The tap's lookup — null after a resolve (a second tap fails honestly). */
    fun byShortId(shortId: String): PendingQuestion? = states.current.byShortId[shortId]

    /**
     * THE QUESTIONS' TASKS (14/11, the any-task law): every taskId with a
     * question still pending — the watcher keeps those subscriptions alive
     * even after the task falls out of the activity window, so an app-side
     * answer still seals the phone's card.
     */
    fun pendingTaskIds(): Set<String> = states.current.byShortId.values.map { it.taskId }.toSet()

    // (answer/toggle/submit/flight deleted 20/12 with the AskUserQuestion cards)

    /** The honest seal: edit the question message with the outcome, drop the buttons, drop the entry. */
    suspend fun resolve(shortId: String, outcome: String) {
        val question = states.decide { state -> removeState(state, shortId) } ?: return
        persist() // the seal empties the registry — the store follows (one transform, both maps)
        if (question.mid > 0) editQuestion(question.mid, outcome, null)
    }

    /** The pure remove decision: both maps lose the entry together. */
    private fun removeState(state: BoardState, shortId: String): Pair<BoardState, PendingQuestion?> {
        val removed = state.byShortId[shortId] ?: return state to null
        val kept = LinkedHashMap(state.byShortId).apply { remove(shortId) }
        val index = HashMap(state.shortIdByRequestId).apply { remove(removed.requestId) }
        return state.copy(byShortId = kept, shortIdByRequestId = index) to removed
    }

    /** The response event's guard: answered from the app → seal the phone's message too. */
    suspend fun resolveByRequestId(requestId: String, outcome: String) {
        val shortId = states.current.shortIdByRequestId[requestId] ?: return
        resolve(shortId, outcome)
    }

    /** The stale guard: the turn sealed/died → every pending question of that task is honestly dead. */
    suspend fun resolveTask(taskId: String, outcome: String) {
        val ids = states.current.byShortId.filterValues { it.taskId == taskId }.keys.toList()
        ids.forEach { resolve(it, outcome) }
    }

    companion object {
        /** The registry's cap — the oldest question evicts (the stream's replay cannot grow it unbounded). */
        const val REGISTRY_CAP = 32

        /** The short ids' shape (`q1`, `q2`, …) — the tap wire's key AND the reload's counter seed. */
        const val SHORT_ID_PREFIX = "q"

        /** The evicted card's honest seal (4/11: an armed dead button's tap answers «no longer pending»). */
        const val EVICTION_TEXT =
            "🗑 Question withdrawn — $REGISTRY_CAP pending ones arrived; send the answer as text if it is still valid"

        /** The buttons' cap per question (Telegram's keyboard sanity). */
        const val QUESTION_OPTIONS_CAP = 8

        /** The plan's verbatim clip in the question message (code points). */
        const val QUESTION_PLAN_CP = 1600

        /** The task title's clip on the card's context line (code points). */
        const val QUESTION_TASK_CP = 80

        /** The subagent origin tag's clip on the card (code points). */
        const val QUESTION_ORIGIN_CP = 80

        /** An option's label cap on the button (Telegram's row sanity). */
        const val QUESTION_LABEL_CAP = 30
    }
}
