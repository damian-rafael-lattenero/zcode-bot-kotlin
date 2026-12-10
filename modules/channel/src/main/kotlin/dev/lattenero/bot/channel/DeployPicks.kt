package dev.lattenero.bot.channel

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray

/**
 * /fleet_deploy_n — the deploy PICKER's pure core: the four apps in the
 * terminal picker's order, the 4-bit mask the buttons carry, the card text
 * and the callback grammar (`depn:s:<mask>` re-renders, `depn:go:<mask>` runs).
 *
 * THE CARD IS THE STATE: every callback carries the mask it would LEAVE
 * behind, so the daemon keeps nothing between taps and a stale card can only
 * re-state its own selection. The enum order is the deploy order too — the
 * fork first (its swap is the one leg that interrupts an open app), the
 * daemon last (its own build boots the daemon out).
 *
 * The flow ([dev.lattenero.bot.daemon.DeployFlow]) owns the door; this file
 * owns every string the phone reads and every byte the buttons send.
 */
@Suppress("TooManyFunctions") // one screen's whole surface: mask, boxes, labels and the receipts
object DeployPicks {

    /** The family's callback prefix — the wiring intercepts it before the tap fallback. */
    const val PREFIX = "depn:"

    /** Nothing picked. */
    const val NO_MASK: Int = 0

    /** Every app picked — derived from the catalog, so it can never go stale. */
    val ALL: Int = App.entries.fold(NO_MASK) { acc, app -> acc or bit(app) }

    /**
     * One deployable app: its mask bit, the deploy target the tap fires, and
     * its phone words — the same catalog the terminal picker shows.
     */
    enum class App(
        val target: DeployCommand.Target,
        val mark: String,
        val appName: String,
        val note: String,
    ) {
        ZCODE(DeployCommand.Target.FORK, "🍴", "zcode", "the app: build, quit, swap, reopen"),
        BRAIN(DeployCommand.Target.BRAIN, "🧠", "brain", "installDist, restart, /ready"),
        BOT(DeployCommand.Target.BOT, "🤖", "bot", "build with tests, install, relaunch"),
        WHATSAPP(DeployCommand.Target.WHATSAPP, "📱", "whatsdigest", "build with tests, install, relaunch"),
    }

    /** A tap's meaning: re-render the card, or fire the picked legs. */
    sealed interface Tap {
        /** Flip a row: [mask] is the selection the card must show next. */
        data class Show(val mask: Int) : Tap

        /** The door: run these legs. */
        data class Go(val mask: Int) : Tap
    }

    /** One leg's spawn outcome — a failure is a value, never an exception out of the door. */
    data class Outcome(val app: App, val failure: String?) {
        /** The launchd job accepted the leg. */
        val landed: Boolean get() = failure == null
    }

    /** The app's contribution to the mask — the declaration order IS the bit order. */
    fun bit(app: App): Int = 1 shl app.ordinal

    /** The label the card and the button share, so they can never disagree. */
    fun label(app: App): String = "${app.mark} ${app.appName}"

    /** The picked apps in CATALOG order — which is the spawn order (the survival law). */
    fun picked(mask: Int): List<App> = App.entries.filter { (mask and bit(it)) != 0 }

    /**
     * The callback body (the `depn:` prefix already stripped) → its tap.
     * Anything malformed or out of range answers null; the caller re-shows
     * the card, never guesses.
     */
    fun parse(action: String): Tap? {
        val parts = action.split(':', limit = 2)
        val mask = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it in NO_MASK..ALL }
        return when {
            mask == null -> null
            parts[0] == "s" -> Tap.Show(mask)
            parts[0] == "go" -> Tap.Go(mask)
            else -> null
        }
    }

    /** The card's text: what each row runs, and what is picked right now. */
    fun card(mask: Int): String = buildString {
        append("🚀 <b>Deploy</b> — tap a row to pick it; 🚀 Deploy runs each picked app as its own job.\n\n")
        for (app in App.entries) {
            append("${box(app, mask)} ${label(app)} — ${app.note}\n")
        }
        append('\n')
        val chosen = picked(mask).map { it.appName }
        append(if (chosen.isEmpty()) "Picked: nothing — tap a row." else "Picked: ${chosen.joinToString(", ")}")
    }

    /** The card's buttons: one toggle per app (it carries the next mask), then the run button. */
    fun keyboard(mask: Int): JsonObject = buildJsonObject {
        putJsonArray("inline_keyboard") {
            for (app in App.entries) {
                add(buildJsonArray { add(Keyboards.button(buttonLabel(app, mask), toggleData(app, mask))) })
            }
            add(buildJsonArray { add(Keyboards.button(runLabel(mask), goData(mask))) })
        }
    }

    /** The button's label — the card's own box, so text and keyboard always agree. */
    fun buttonLabel(app: App, mask: Int): String = "${box(app, mask)} ${label(app)}"

    /** The toggle's data: the mask AFTER the flip, so the tap needs no server state. */
    fun toggleData(app: App, mask: Int): String = "${PREFIX}s:${mask xor bit(app)}"

    /** The run button's label — the picked count is the honest answer to "what will fire". */
    fun runLabel(mask: Int): String = "🚀 Deploy (${picked(mask).size})"

    /** The run button's data: the mask itself, exactly what the owner saw. */
    fun goData(mask: Int): String = "${PREFIX}go:$mask"

    /** The announce that must LAND before any spawn — the door's receipt. */
    fun announce(free: List<App>, skipped: List<App>): String {
        val names = free.joinToString(", ") { label(it) }
        val skipNote = skipped.takeIf { it.isNotEmpty() }
            ?.joinToString(", ") { label(it) }
            ?.let { "\n⚠️ Skipped (job still running): $it" }
            .orEmpty()
        return "🚀 Deploying: $names — each as its own job; the scripts speak their own phases." +
            " /fleet_deploy_status shows progress.$skipNote"
    }

    /** The card's flown shape — the keyboard is gone, the picked legs are marked. */
    fun flownCard(free: List<App>, skipped: List<App>): String = buildString {
        append("🚀 <b>Deploy</b>\n")
        append("▶️ in flight: ${free.joinToString(", ") { label(it) }}\n")
        if (skipped.isNotEmpty()) append("⚠️ skipped (job running): ${skipped.joinToString(", ") { label(it) }}")
    }

    /** The final receipt: what landed (with the two doors to watch it) and what did not. */
    fun spawnedNote(outcomes: List<Outcome>): String {
        val landed = outcomes.filter { it.landed }
        val failed = outcomes.filterNot { it.landed }
        return buildString {
            if (landed.isNotEmpty()) {
                append("🛠 Launched detached: ${landed.joinToString(", ") { label(it.app) }} — ")
                append("/fleet_deploy_status shows progress; /file brings the logs.\n")
            }
            for (outcome in failed) {
                append("❌ ${label(outcome.app)} did not launch: ${outcome.failure}\n")
            }
        }.trimEnd()
    }

    /** The empty pick: tapping 🚀 Deploy (0) must explain, never fire. */
    const val EMPTY = "⚠️ Pick at least one app — tap a [ ] row to flip it, then 🚀 Deploy."

    /** Everything picked is already running — the in-flight refusal, with the two honest doors. */
    const val ALL_IN_FLIGHT =
        "⏳ Every picked app is already in flight — its launchd job is still running. " +
            "/fleet_deploy_status shows progress; /fleet_deploy_stop kills it."

    private fun box(app: App, mask: Int): String = if ((mask and bit(app)) != 0) "[x]" else "[ ]"
}
