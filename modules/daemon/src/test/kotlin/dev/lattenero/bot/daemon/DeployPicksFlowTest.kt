package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.DeployCommand
import dev.lattenero.bot.channel.DeployCommand.Target
import dev.lattenero.bot.channel.DeployPicks
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * /fleet_deploy_n's door pinned: the card (four boxes + the run button), a
 * toggle editing the TAPPED message in place (the callback carries the card
 * id — the daemon remembers nothing), the empty pick refusing, the owner
 * gate, the announce-before-spawn order with its receipt law, the in-flight
 * skip, a failed leg as a VALUE (the rest still fire) and the survival
 * order: fork first, the daemon last. The effects are recorders.
 */
class DeployPicksFlowTest {

    /** The recorder: what was said, what was edited, what spawned, in order. */
    private inner class Rig(
        var announceLands: Long? = 111L,
        /** The one target whose spawn throws (null = every leg lands). */
        private val failFor: Target? = null,
        private val editWorks: Boolean = true,
        /** THE DURABLE JOB STATE: a spent slot's job still runs. */
        private val durableBusy: Boolean = true,
    ) {
        val spoken = mutableListOf<Triple<String, Boolean, JsonObject?>>()
        val events = mutableListOf<String>()
        val spawned = mutableListOf<Target>()
        val edits = mutableListOf<Triple<Long, String, JsonObject?>>()

        val say: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
            spoken.add(Triple(text, loud, markup))
            events.add("say")
            announceLands
        }

        val edit: suspend (Long, String, JsonObject?) -> Boolean = { messageId, text, markup ->
            edits.add(Triple(messageId, text, markup))
            events.add("edit:$messageId")
            editWorks
        }

        val spawn: suspend (Target) -> Unit = { target ->
            events.add("spawn:$target")
            if (target == failFor) throw IllegalStateException("launchctl said no")
            spawned += target
        }

        val busy: suspend (Target) -> Boolean = { durableBusy }
    }

    private fun flow(rig: Rig, owner: Long? = OWNER): DeployFlow =
        DeployFlow(
            machine = DeployCommand(),
            say = rig.say,
            edit = rig.edit,
            spawn = rig.spawn,
            busy = rig.busy,
            clearInFlight = { true },
            ownerUserId = { owner },
        )

    @Test
    fun theCardOffersFourBoxesAndTheDoor(): Unit = runTest {
        val rig = Rig()
        flow(rig).onPicksText()
        val (text, loud, markup) = rig.spoken.single()
        assertEquals(false, loud)
        assertTrue(text.contains("[ ] 🍴 zcode"), text)
        assertTrue(text.contains("[ ] 🧠 brain"), text)
        assertTrue(text.contains("[ ] 🤖 bot"), text)
        assertTrue(text.contains("[ ] 📱 whatsdigest"), text)
        val rows = assertNotNull(assertNotNull(markup, "the card carries a keyboard").jsonObject["inline_keyboard"])
            .jsonArray
        assertEquals(5, rows.size)
        assertEquals("depn:s:1", dataOf(rows[0].jsonArray.single()))
        assertEquals("depn:go:0", dataOf(rows[4].jsonArray.single()))
        assertEquals(0, rig.spawned.size)
    }

    @Test
    fun aToggleEditsTheTappedMessageInPlace(): Unit = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onPicksText()
        f.onPicksTap("s:2", OWNER, CARD) // the brain box, on the card the tap names
        val (mid, text, markup) = rig.edits.single()
        assertEquals(CARD, mid)
        assertTrue(text.contains("[x] 🧠 brain"), text)
        assertTrue(text.endsWith("Picked: brain"), text)
        val rows = assertNotNull(assertNotNull(markup, "the toggle keeps a keyboard").jsonObject["inline_keyboard"])
            .jsonArray
        assertEquals("depn:go:2", dataOf(rows[4].jsonArray.single()))
        assertEquals(1, rig.spoken.size, "no second card was born: the edit was the card")
    }

    @Test
    fun aLostCardBirthsAFreshOne(): Unit = runTest {
        val rig = Rig(editWorks = false)
        val f = flow(rig)
        f.onPicksText()
        f.onPicksTap("s:8", OWNER, CARD) // whatsdigest; the edit fails
        assertEquals(2, rig.spoken.size, "a failed edit never leaves a dead button")
        assertTrue(rig.spoken.last().first.contains("[x] 📱 whatsdigest"), rig.spoken.last().first)
    }

    @Test
    fun anUnknownTapReShowsTheCardAndNeverSpawns(): Unit = runTest {
        val rig = Rig()
        flow(rig).onPicksTap("junk", OWNER, NO_CARD)
        assertEquals(1, rig.spoken.size)
        assertEquals(0, rig.spawned.size)
        assertEquals(0, rig.edits.size)
    }

    @Test
    fun theEmptyPickExplainsAndFiresNothing(): Unit = runTest {
        val rig = Rig()
        flow(rig).onPicksTap("go:0", OWNER, CARD)
        assertEquals(DeployPicks.EMPTY, rig.spoken.single().first)
        assertEquals(0, rig.spawned.size)
    }

    @Test
    fun thePickedDoorAnnouncesBeforeItSpawns(): Unit = runTest {
        val rig = Rig()
        flow(rig).onPicksTap("go:5", OWNER, CARD) // zcode + bot
        // the survival order: the fork first, the daemon (bot) last
        assertEquals(listOf(Target.FORK, Target.BOT), rig.spawned)
        // the door's order, witnessed: the card dies → announce → spawns → receipt
        assertEquals(listOf("edit:$CARD", "say", "spawn:FORK", "spawn:BOT", "say"), rig.events)
        assertEquals(null, rig.edits.single().third, "the card dies: its keyboard is stripped")
        assertTrue(rig.spoken.first().first.contains("Deploying: 🍴 zcode, 🤖 bot"), rig.spoken.first().first)
        assertEquals(true, rig.spoken.first().second, "the announce is LOUD — the door's receipt")
        assertTrue(rig.spoken.last().first.contains("Launched detached"), rig.spoken.last().first)
    }

    @Test
    fun theReceiptLawRefusesBlindSpawns(): Unit = runTest {
        val rig = Rig(announceLands = null)
        flow(rig).onPicksTap("go:5", OWNER, CARD)
        assertEquals(0, rig.spawned.size, "no announce that landed, no spawn")
        assertEquals(DeployFlow.ANNOUNCE_FAILED, rig.spoken.last().first)
    }

    @Test
    fun theOwnerGateRefusesWithZeroSpawns(): Unit = runTest {
        val rig = Rig()
        flow(rig).onPicksTap("go:15", INTRUDER, CARD)
        assertEquals(DeployFlow.NOT_OWNER, rig.spoken.single().first)
        assertEquals(0, rig.spawned.size)
        assertEquals(0, rig.edits.size)
    }

    @Test
    fun anInFlightLegIsSkippedAndNamed(): Unit = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onPicksTap("go:2", OWNER, CARD) // brain flies; its slot is spent
        f.onPicksTap("go:6", OWNER, CARD) // brain + bot: brain is still running
        assertEquals(listOf(Target.BRAIN, Target.BOT), rig.spawned)
        val announce = rig.spoken.last { it.first.contains("Deploying:") }
        assertTrue(announce.first.contains("Skipped (job still running): 🧠 brain"), announce.first)
    }

    @Test
    fun everythingInFlightIsRefusedWithTheTwoDoors(): Unit = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onPicksTap("go:5", OWNER, CARD)
        f.onPicksTap("go:5", OWNER, CARD)
        assertEquals(2, rig.spawned.size, "a second tap of the dead card never spawns again")
        assertEquals(DeployPicks.ALL_IN_FLIGHT, rig.spoken.last().first)
    }

    @Test
    fun aFailedLegIsAValueAndTheRestStillFire(): Unit = runTest {
        val rig = Rig(failFor = Target.FORK)
        flow(rig).onPicksTap("go:5", OWNER, CARD) // zcode + bot
        assertEquals(listOf(Target.BOT), rig.spawned, "the fork failed; the daemon still fired")
        val receipt = rig.spoken.last().first
        assertTrue(receipt.contains("❌ 🍴 zcode did not launch: launchctl said no"), receipt)
        assertTrue(receipt.contains("Launched detached: 🤖 bot"), receipt)
    }

    private fun dataOf(button: JsonElement): String =
        assertNotNull(button.jsonObject["callback_data"], "callback_data").jsonPrimitive.content

    private companion object {
        const val OWNER = 7L
        const val INTRUDER = 13L
        const val CARD = 42L
        const val NO_CARD = 0L
    }
}
