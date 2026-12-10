package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText
import dev.lattenero.bot.transport.CH_REPLY
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.IOException
import kap.fs.AtomicFile

private val log = KotlinLogging.logger {}

/**
 * The LAST PROMPT store — /retry's ammo (Python's F22, workers.py's
 * `_save_last_prompt`: the prompt is saved when a turn starts, so /retry
 * always has something to relaunch after a failure, crash or timeout).
 *
 * One JSON object `{sid, text, ts}` on disk (the daemon's own state dir —
 * never Python's hooks/state: the daemon never shared that file, this is
 * a NEW additive contract). The write is kap-fs's AtomicFile (pid-suffixed
 * tmp, fsync, atomic replace). The read is
 * honest: a missing file, torn JSON or wrong shape answers null —
 * nothing invented, nothing thrown, /retry says the truthful «nada».
 */
class LastPrompt(private val file: File) {

    /** The saved prompt: the session it fired at, the verbatim text, the fire's clock. */
    data class Saved(val sid: String, val text: String, val ts: Long)

    /** Saves (overwrites) the last prompt — the text capped to the outbox's own CH_REPLY. */
    @Synchronized
    fun save(sid: String, text: String, ts: Long) {
        val body: JsonObject = buildJsonObject {
            put("sid", JsonPrimitive(sid))
            put("text", JsonPrimitive(PyText.take(text, CH_REPLY)))
            put("ts", JsonPrimitive(ts))
        }
        try {
            AtomicFile.writeText(file, body.toString())
        } catch (_: IOException) {
            // best-effort: a lost save is a /retry with nothing newer, never a crash
            log.debug { "last prompt not saved (best-effort)" }
        }
    }

    /** The saved prompt, or null when there is none (missing/torn/unreadable — the honest default). */
    @Synchronized
    fun load(): Saved? = try {
        if (!file.exists()) {
            null
        } else {
            (Json.parseToJsonElement(file.readText()) as? JsonObject)?.let { root ->
                val text = root.str("text")?.takeIf { it.isNotBlank() } ?: return@let null
                Saved(sid = root.str("sid").orEmpty(), text = text, ts = root.long("ts") ?: 0L)
            }
        }
    } catch (_: Exception) {
        null // torn JSON, unreadable: the file only ever holds this one shape (LiveOrphanStore's law)
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}
