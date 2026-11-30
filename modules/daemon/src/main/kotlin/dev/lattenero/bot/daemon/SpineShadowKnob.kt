package dev.lattenero.bot.daemon

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/** One boolean switch's reading: its value plus the complaint, if any. */
data class SpineShadowKnobReading(val on: Boolean, val warning: String? = null)

/**
 * B4's shadow-spine knob: `spine_shadow` in the same `<home>/daemon.json`
 * the send/poll/rich_voice knobs live in — read ONCE at boot (a flip is a
 * kickstart). SHIPPED OFF: OFF is the strict zero — the hub gets no tap,
 * no collector runs, the daemon is byte-for-byte the pre-B4 one. ON runs
 * the staged spine over the hub's ACCEPTED frames (the gate output) and
 * verdicts it against the live fold — LOG ONLY, the send path untouched
 * (docs/u5-render-design.md 5-steps 29/11: the golden-parity soak machine).
 * A bad reading is OFF loudly (a typo must never start a second fold engine).
 */
object SpineShadowKnob {

    const val KEY = "spine_shadow"

    @Suppress("TooGenericExceptionCaught") // any read failure is the same answer: OFF, loudly
    fun load(file: File): SpineShadowKnobReading = when {
        !file.exists() -> SpineShadowKnobReading(false)

        else -> try {
            val root = Json.parseToJsonElement(file.readText()) as? JsonObject
            when (val value = root?.get(KEY)) {
                null -> SpineShadowKnobReading(false) // no key: the honest OFF of a pre-B4 file

                is JsonPrimitive -> when {
                    value.isString ->
                        parseSpelling(value.content)
                            ?: SpineShadowKnobReading(false, "unknown '$KEY' value \"${value.content}\" — staying OFF")

                    value.content == "true" -> SpineShadowKnobReading(true)
                    value.content == "false" -> SpineShadowKnobReading(false)
                    else -> SpineShadowKnobReading(false, "unknown '$KEY' value ${value.content} — staying OFF")
                }

                else -> SpineShadowKnobReading(false, "'$KEY' is not a boolean — staying OFF")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SpineShadowKnobReading(false, "unreadable (${e.message}) — staying OFF")
        }
    }

    private fun parseSpelling(s: String): SpineShadowKnobReading? = when (s.trim().lowercase()) {
        "true", "on", "yes", "1" -> SpineShadowKnobReading(true)
        "false", "off", "no", "0" -> SpineShadowKnobReading(false)
        else -> null
    }
}
