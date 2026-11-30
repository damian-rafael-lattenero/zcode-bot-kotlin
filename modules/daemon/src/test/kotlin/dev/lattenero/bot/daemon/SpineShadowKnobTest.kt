package dev.lattenero.bot.daemon

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The spine_shadow knob's reading rules: OFF is the shipped state, OFF is
 * the degrade of every bad reading — a typo must never start a second fold
 * engine next to the live one. The knob-off daemon is byte-identical: the
 * hub gets no tap, no collector runs, nothing shadow exists.
 */
class SpineShadowKnobTest {

    private fun knob(json: String?): SpineShadowKnobReading {
        val f = Files.createTempDirectory("knob").resolve("daemon.json").toFile()
        if (json != null) f.writeText(json)
        return SpineShadowKnob.load(f)
    }

    @Test
    fun missingFileAndMissingKeyAreSilentlyOff() {
        assertEquals(SpineShadowKnobReading(false), knob(null))
        assertEquals(SpineShadowKnobReading(false), knob("""{"send":"live"}"""))
    }

    @Test
    fun trueTurnsItOn() {
        assertTrue(knob("""{"send":"live","spine_shadow":true}""").on)
        assertTrue(knob("""{"spine_shadow":true}""").on)
    }

    @Test
    fun falseAndSpellings() {
        assertFalse(knob("""{"spine_shadow":false}""").on)
        assertTrue(knob("""{"spine_shadow":"on"}""").on)
        assertTrue(knob("""{"spine_shadow":"YES"}""").on)
        assertFalse(knob("""{"spine_shadow":"off"}""").on)
    }

    @Test
    fun badValuesAreOffLoudly() {
        val typo = knob("""{"spine_shadow":"mañana"}""")
        assertFalse(typo.on)
        assertEquals("unknown 'spine_shadow' value \"mañana\" — staying OFF", typo.warning)

        val number = knob("""{"spine_shadow":3}""")
        assertFalse(number.on)
        assertEquals("unknown 'spine_shadow' value 3 — staying OFF", number.warning)

        val array = knob("""{"spine_shadow":[true]}""")
        assertFalse(array.on)
        assertEquals("'spine_shadow' is not a boolean — staying OFF", array.warning)

        val broken = knob("""{"spine_shadow":tru""")
        assertFalse(broken.on)
        assertTrue((broken.warning ?: "null") .startsWith("unreadable"))
    }

    @Test
    fun noWarningOnCleanReadings() {
        assertNull(knob("""{"spine_shadow":true}""").warning)
        assertNull(knob("""{"spine_shadow":false}""").warning)
        assertNull(knob("""{"poll":true}""").warning)
    }
}
