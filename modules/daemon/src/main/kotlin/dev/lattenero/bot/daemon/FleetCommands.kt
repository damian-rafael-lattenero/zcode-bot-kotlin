package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.NuTable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * /fleet_<verbo> (24/11): EVERY nushell command of the Mac, one phone door.
 *
 * The hub owns the table — `fleet list --json` in ~/Scripts/scripts/fleet.nu —
 * and the daemon READS it at call time, so a new script is a new Telegram
 * command the day it lands (no Kotlin edit, no restart). The name mapping is
 * mechanical: `/fleet_ram_clean` -> verb `ram-clean`.
 *
 * The five deploy verbs never ride the runner: they go to the deploy flow
 * (launchd one-shot), because a ten-minute gradle build must not die at the
 * shared subprocess budget — and the deploy flow already owns the in-flight
 * lock, the owner gate and the one-tap card.
 *
 * The pure half lives here (mapping, discovery parse, gate, words); the
 * subprocess machinery is [NuScriptRunner]'s, the wiring throat is
 * `fleetNow`.
 */
@Suppress("TooManyFunctions") // one family's whole surface: mapping, routing, discovery, gate, words
internal object FleetCommands {

    /** The Telegram prefix — every command of this family starts with it. */
    const val PREFIX = "/fleet_"

    /** The hub's door (the interpreter and budget live in [NuScriptRunner]). */
    const val SCRIPT = "/Users/lattenero/Scripts/scripts/fleet.nu"

    /** One row of `fleet list --json` — what the phone needs to offer a verb. */
    internal data class Verb(
        val name: String,
        val kind: String,
        val script: String,
        val arguments: String,
        val description: String,
    )

    /** One phone line, parsed once: the verb (null = the list) and the argv it RUNS. */
    internal data class Call(val verb: String?, val argv: List<String>)

    /**
     * BOTH forms answer the same verb — the owner's `/fleet ram-clean --clean`
     * and the Telegram-menu tap `/fleet_ram_clean --clean`:
     *   /fleet <verbo> [args...]      the space form (what the owner types)
     *   /fleet_<verbo> [args...]      the tap form (what the menu registers)
     * A bare `/fleet` or `/fleet list` answers the list (verb = null / "list").
     * The argv comes back as the edge RUNS it: [phoneArgv] folds the verb's
     * bare-form default in, so a bare tap IS its verb's action.
     */
    internal fun callOf(text: String): Call {
        val words = text.trim().split(WHITESPACE).filter { it.isNotEmpty() }
        val head = words.firstOrNull() ?: ""
        val tail = words.drop(1)
        val verb = when {
            head == "/fleet" -> tail.firstOrNull()?.replace('_', '-')
            head.startsWith(PREFIX) -> head.removePrefix(PREFIX).replace('_', '-')
            else -> null
        }
        val argv = if (head == "/fleet") tail.drop(1) else tail
        val named = verb?.takeIf { it.isNotEmpty() }
        return Call(verb = named, argv = phoneArgv(named ?: "", argv))
    }

    /**
     * THE PHONE DIALECT (the owner's ruling, 24/11): the menu tap carries no
     * arguments, and `/fleet_ram_clean` must BE the clean — before this, the
     * bare form fell into the script's read-only plan, so the tap looked like
     * it did nothing. One row per verb: the [default] its bare form runs with,
     * and the [words] the phone may say instead of the script's own flags
     * (`report` = the read-only leg, spelled exactly as /ram_clean spells it;
     * the script has no positional, so it maps to the bare argv). Anything
     * unlisted rides verbatim.
     */
    internal data class Dialect(val default: List<String>, val words: Map<String, List<String>> = emptyMap())

    private val DIALECTS: Map<String, Dialect> = mapOf(
        "ram-clean" to Dialect(
            default = listOf("--clean"),
            words = mapOf("clean" to listOf("--clean"), "report" to emptyList()),
        ),
    )

    /** The argv the edge runs: the bare default, the spelled word, or the words as typed. */
    internal fun phoneArgv(verb: String, argv: List<String>): List<String> {
        val dialect = DIALECTS[verb] ?: return argv
        return if (argv.isEmpty()) dialect.default else dialect.words[argv.joinToString(" ")] ?: argv
    }

    /** Is this text ours at all? `/fleet` alone (the menu's tap) counts too. */
    internal fun isFleet(text: String): Boolean {
        val word = text.substringBefore(' ')
        return word == "/fleet" || word.startsWith(PREFIX)
    }

    /**
     * The deploy legs ride [DeployFlow] (launchd one-shot): one verb per leg,
     * the same name the hub's file carries (27/11: the `zcode-*` alias twins
     * died — one name per command, the hub discovered the rest).
     */
    internal fun deployTarget(text: String): String? = when (callOf(text).verb) {
        "deploy-all" -> "all"
        "deploy-brain" -> "brain"
        "deploy-bot" -> "bot"
        "deploy-fork" -> "fork"
        "deploy-whatsapp" -> "whatsapp"
        else -> null
    }

    /**
     * /fleet_deploy_n (10/12): the interactive picker's phone twin. The verb
     * exists in the hub for the terminal; on the phone it never rides the
     * runner (a screen needs a TTY) — the wiring answers with the picker
     * card, and the card's taps run the picked legs through the deploy flow.
     */
    internal fun isDeployPicks(text: String): Boolean = callOf(text).verb == "deploy-n"

    /**
     * The hard restart rides its OWN throat, like the deploy legs: the verb
     * KILLS the app, so it never runs in the generic script runner — the
     * wiring arms a Ghostty tab outside ZCode instead.
     */
    internal fun isRestartZcode(text: String): Boolean = callOf(text).verb == "restart-zcode"

    /**
     * Only the BARE form is the live tab: the restart is always the hard
     * one, so there is no `--force` spelling and no soft half. Any argument
     * — `--dry-run` first — rides the generic runner, where the hub's own
     * parser makes it read-only or refuses it: a phone typo never kills
     * the app.
     */
    internal fun isRestartLive(text: String): Boolean = callOf(text).argv.isEmpty()

    /** The discovery argv — `fleet list --json`. */
    internal fun discoveryArgv(): List<String> = listOf("list", "--json")

    /** The log home per verb — the last run is the whole truth. */
    internal fun logFileFor(verb: String): String = "fleet-$verb.log"

    /** The discovery run has its own log — it never overwrites a verb's last run. */
    internal const val DISCOVERY_LOG = "fleet-discovery.log"

    /** A fleet answer in the two dialects: HTML for sendMessage, markdown for sendRichMessage. */
    internal data class Reply(val plain: String, val rich: String?)

    /**
     * The rich body of a verb's run: rich HTML (Bot API 10.1) so a clean nu
     * table becomes a real table on the phone; anything the parser refuses
     * rides an escaped `<pre>` — the monospace truth, never invented columns.
     * [RichRequest.htmlRich] owns the `<br>` law at the envelope.
     */
    internal fun richOf(row: Verb, argv: List<String>, exit: Int, tookMs: Long, out: String): String =
        richOf("fleet " + row.name, argv.joinToString(" ").ifEmpty { "-" }, exit, tookMs, out)

    /** The same body for a command with its own words (/ram_clean, /fleet_healthcheck). */
    internal fun richOf(label: String, mode: String, exit: Int, tookMs: Long, out: String): String {
        val body = NuTable.toRichHtml(out.trimEnd()) ?: ("<pre>" + escapeHtml(out.trimEnd()) + "</pre>")
        val verdict = if (exit == 0) "" else " · exit $exit"
        return "<b>🧰 $label</b> ($mode) · ${tookMs / MS_PER_SECOND}s$verdict\n\n$body"
    }

    private const val MS_PER_SECOND = 1000L

    /**
     * Discovery parse: `fleet list --json` -> rows. Tolerant by design — a
     * malformed payload answers empty and the caller says it could not read
     * the table, never half a menu that would refuse valid verbs.
     */
    internal fun parse(json: String): List<Verb> = runCatching {
        Json.parseToJsonElement(json).jsonArray.mapNotNull { element ->
            val row = element.jsonObject
            Verb(
                name = row.string("name") ?: return@mapNotNull null,
                kind = row.string("kind") ?: "script",
                script = row.string("script") ?: return@mapNotNull null,
                arguments = row.string("arguments") ?: "-",
                description = row.string("description") ?: "-",
            )
        }
    }.getOrDefault(emptyList())

    /**
     * THE SECOND LOCK (the /deploy and /ram_clean law): every verb runs code
     * on the Mac, several of them destructive — the sender is re-checked
     * against the owner before the edge spawns. Fail-closed.
     */
    internal fun gate(fromId: Long?, owner: Long?): String? =
        if (fromId == null || owner == null || fromId != owner) NOT_OWNER else null

    internal const val NOT_OWNER = "🚫 Only the owner runs Mac commands."

    internal const val DISCOVERY_FAILED =
        "⚠️ Could not read the command list (`fleet list --json` failed) — the daemon is still alive."

    internal const val USAGE =
        "🧰 /fleet_<verb> — EVERY nu command on the Mac.\n" +
            "🧰 /fleet_list — the full list (verb, arguments, what it is for)."

    /**
     * The phone sends with parse_mode=HTML, so every `<`, `>` and `&` in DATA
     * is a tag to Telegram: `[repo] <path>` made the whole list a poison item
     * — rejected five times and dropped (measured 24/11, the owner's first
     * `/fleet_list`: the bot answered nothing at all).
     */
    internal fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    /** The phone's table: one line per verb — the description clipped, the args named. */
    internal fun listText(verbs: List<Verb>): String {
        if (verbs.isEmpty()) return DISCOVERY_FAILED
        val lines = verbs.map { v ->
            val desc = if (v.description.length <= DESCRIPTION_MAX) {
                v.description
            } else {
                v.description.take(DESCRIPTION_MAX).substringBeforeLast(' ') + "…"
            }
            val takes = if (v.arguments == "-") "" else " ${v.arguments}"
            "• /fleet_${v.name.replace('-', '_')}${escapeHtml(takes)} — ${escapeHtml(desc)}"
        }
        return (listOf("🧰 <b>${verbs.size} nu commands</b> — /fleet_&lt;verb&gt; [args]:", "") + lines)
            .joinToString("\n")
    }

    internal fun unknown(verb: String, verbs: List<Verb>): String {
        val near = verbs.map { it.name }.filter { it.startsWith(verb.take(4)) }
        val hint = if (near.isEmpty()) "" else "\ndid you mean: ${near.joinToString(" · ") { it.replace('-', '_') }}?"
        return "🤷 The verb «${escapeHtml(verb)}» does not exist — /fleet_list has the ${verbs.size}.$hint"
    }

    /** The timeout words — the shared edge names the budget it burned. */
    internal fun timeout(verb: String, budgetSeconds: Long): String =
        "⏱ /fleet_${verb.replace('-', '_')} did not finish in $budgetSeconds s — I killed it; " +
            "something wedged it (network? lock?): try again in a moment."

    /**
     * Does this verb NEED an argument the phone did not send? The signature's
     * required positionals are the ones rendered quoted (`"repo" <path>`);
     * optional ones ride in brackets and a rest rides with `...`. Running a
     * verb with a missing required argument earns a raw parse error the owner
     * reads as silence — the usage line is the honest answer instead.
     */
    internal fun missingRequired(arguments: String, argv: List<String>): Boolean {
        if (argv.isNotEmpty()) return false
        return arguments.split(" · ").any { part ->
            part.startsWith("\"") && !part.startsWith("[") && !part.startsWith("...")
        }
    }

    /** The one-verb usage: what it takes and what it does. */
    internal fun usageOf(v: Verb): String {
        val takes = if (v.arguments == "-") "no arguments" else escapeHtml(v.arguments)
        return "🧰 <b>/fleet_${v.name.replace('-', '_')}</b> — $takes\n${escapeHtml(v.description)}\n" +
            "Tip: /fleet ${v.name} <args> works too."
    }

    internal const val ERRORED = "⚠️ The command could not run — the daemon is still alive: "

    /** 4096 chars is Telegram's ceiling; 26 verbs × ~120 chars fit with air. */
    private const val DESCRIPTION_MAX = 110
    private val WHITESPACE = Regex("\\s+")

    private fun JsonObject.string(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.content
}
