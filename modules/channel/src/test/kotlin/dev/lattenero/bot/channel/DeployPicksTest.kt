package dev.lattenero.bot.channel

import dev.lattenero.bot.channel.DeployCommand.Target
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * /fleet_deploy_n's pure half pinned: the catalog (four apps, the terminal
 * picker's order, one deploy target each), the mask round-trip, the callback
 * grammar, the card's box vocabulary and the two receipts. The door itself
 * is DeployFlow's, pinned in the daemon module.
 */
class DeployPicksTest {

    @Test
    fun theCatalogIsTheTerminalPickersOrder() {
        assertEquals(
            listOf("zcode", "brain", "bot", "whatsdigest"),
            DeployPicks.App.entries.map { it.appName },
        )
        assertEquals(
            listOf(Target.FORK, Target.BRAIN, Target.BOT, Target.WHATSAPP),
            DeployPicks.App.entries.map { it.target },
        )
        assertEquals(DeployPicks.ALL, DeployPicks.App.entries.fold(0) { acc, app -> acc or DeployPicks.bit(app) })
    }

    @Test
    fun theMaskIsTheSelection() {
        assertEquals(emptyList(), DeployPicks.picked(DeployPicks.NO_MASK))
        assertEquals(listOf(DeployPicks.App.BRAIN, DeployPicks.App.BOT), DeployPicks.picked(2 or 4))
        assertEquals(DeployPicks.App.entries, DeployPicks.picked(DeployPicks.ALL)) // catalog order, not click order
    }

    @Test
    fun theCallbackGrammarIsTwoWordsAndAMask() {
        assertEquals(DeployPicks.Tap.Show(5), DeployPicks.parse("s:5"))
        assertEquals(DeployPicks.Tap.Go(0), DeployPicks.parse("go:0"))
        assertNull(DeployPicks.parse("go:16")) // out of range: never a guess
        assertNull(DeployPicks.parse("s:-1"))
        assertNull(DeployPicks.parse("go:"))
        assertNull(DeployPicks.parse("go:1:2"))
        assertNull(DeployPicks.parse("x:1"))
        assertNull(DeployPicks.parse(""))
    }

    @Test
    fun theCardShowsTheOwnersBoxVocabulary() {
        val card = DeployPicks.card(2 or 4) // brain + bot
        assertTrue(card.startsWith("🚀 <b>Deploy</b>"), card)
        assertTrue(card.contains("[ ] 🍴 zcode — the app: build, quit, swap, reopen"), card)
        assertTrue(card.contains("[x] 🧠 brain — installDist, restart, /ready"), card)
        assertTrue(card.contains("[x] 🤖 bot — build with tests, install, relaunch"), card)
        assertTrue(card.contains("[ ] 📱 whatsdigest — build with tests, install, relaunch"), card)
        assertTrue(card.endsWith("Picked: brain, bot"), card)
        assertTrue(DeployPicks.card(DeployPicks.NO_MASK).endsWith("Picked: nothing — tap a row."))
    }

    @Test
    fun everyButtonCarriesTheStateItWouldLeaveBehind() {
        val keyboard = assertNotNull(
            DeployPicks.keyboard(2 or 4).jsonObject["inline_keyboard"],
            "the card carries a keyboard",
        )
        val rows = keyboard.jsonArray
        assertEquals(5, rows.size) // four toggles + the door

        val brainOff = rows[1].jsonArray.single()
        assertEquals("[x] 🧠 brain", contentOf(brainOff, "text"))
        assertEquals("depn:s:4", contentOf(brainOff, "callback_data")) // flips brain off

        val run = rows[4].jsonArray.single()
        assertEquals("🚀 Deploy (2)", contentOf(run, "text"))
        assertEquals("depn:go:6", contentOf(run, "callback_data"))

        for (row in rows) {
            for (button in row.jsonArray) {
                val data = contentOf(button, "callback_data")
                assertTrue(Keyboards.callbackDataValid(data), data) // Telegram's 64-byte law
            }
        }
    }

    @Test
    fun theAnnounceAndTheReceiptsNameEveryLeg() {
        val free = DeployPicks.picked(1 or 2)
        val skipped = DeployPicks.picked(4)
        val announce = DeployPicks.announce(free, skipped)
        assertTrue(announce.contains("Deploying: 🍴 zcode, 🧠 brain"), announce)
        assertTrue(announce.contains("Skipped (job still running): 🤖 bot"), announce)

        val flown = DeployPicks.flownCard(free, skipped)
        assertTrue(flown.contains("▶️ in flight: 🍴 zcode, 🧠 brain"), flown)
        assertTrue(flown.contains("skipped (job running): 🤖 bot"), flown)

        val note = DeployPicks.spawnedNote(
            listOf(
                DeployPicks.Outcome(DeployPicks.App.ZCODE, null),
                DeployPicks.Outcome(DeployPicks.App.BRAIN, "launchctl said no"),
            ),
        )
        assertTrue(note.contains("Launched detached: 🍴 zcode"), note)
        assertTrue(note.contains("❌ 🧠 brain did not launch: launchctl said no"), note)
    }

    /** A button field named by the test — never a bare `!!` (the U12 totality law). */
    private fun contentOf(button: JsonElement, field: String): String =
        assertNotNull(button.jsonObject[field], "button field $field").jsonPrimitive.content
}
