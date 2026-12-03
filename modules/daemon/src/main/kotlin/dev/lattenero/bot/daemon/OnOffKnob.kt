package dev.lattenero.bot.daemon

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** One on/off knob's reading: its value plus the complaint, if any. */
data class OnOffReading(val on: Boolean, val warning: String? = null)

/**
 * THE ON/OFF KNOBS in `<home>/daemon.json`, read ONCE at boot. The house
 * rule for the owner's explicit orders: a missing file, an absent key or
 * garbage all STAY ON (the warning lands in daemon.jsonl); only an explicit
 * `false` silences. OFF means the pre-feature daemon, byte for byte.
 *
 * - [RICH_VOICE] (the owner, 5/11): the LLM's voice as Bot API 10.x rich
 *   messages — the violet channel.
 * - [CARBON] (the owner, 3/12): every born-once main-lane message is a PNG
 *   carbon card painted by silicon ([CarbonLane]); OFF is the text shapes.
 */
object OnOffKnob {

    const val RICH_VOICE = "rich_voice"
    const val CARBON = "carbon"

    fun load(file: File, key: String): OnOffReading {
        if (!file.exists()) return ON
        // the file's own read is a pure parse conversion (the CE law's
        // honest shape): a torn file is the same answer as a missing one.
        val parsed = runCatching { Json.parseToJsonElement(file.readText()) as? JsonObject }
        return parsed.getOrNull()?.let { root -> readingOf(root, key) }
            ?: onLoud("unreadable (${parsed.exceptionOrNull()?.message}) — staying ON")
    }

    private fun readingOf(root: JsonObject, key: String): OnOffReading = when (val value = root[key]) {
        null -> ON // no key: the file predates the feature — the order still stands

        is JsonPrimitive -> when (value.content) {
            "true" -> ON
            "false" -> OFF
            else -> onLoud("unknown '$key' value ${value.content} — staying ON")
        }

        else -> onLoud("'$key' is not a boolean — staying ON")
    }

    private val ON = OnOffReading(true)
    private val OFF = OnOffReading(false)

    private fun onLoud(warning: String): OnOffReading = OnOffReading(true, warning)
}
