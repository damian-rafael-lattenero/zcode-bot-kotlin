package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.DeployCommand
import dev.lattenero.bot.channel.DeployCommand.Target
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * B6 — /deploy's wiring half pinned, THE ONE-TAP LAW (the owner's order,
 * 4/11): THE DOOR's order (the row dies → announce FIRST → spawn AFTER —
 * never reversed), the door's receipt law (an announce that did not land
 * refuses the spawn — no blind restarts), the LOUD failure when the spawn
 * edge throws, the owner gate with ZERO spawns on refusal, the button row
 * dying on the card (the edit called with the card's own born id), the
 * in-flight refusal of a SPENT TARGET (per-target, the owner's 10/11 fix)
 * while other targets still fly, ALL spawning fork FIRST then daemon then
 * WhatsApp (siblings survive each other's bootouts), and the stale
 * dep:both card answering as ALL. The `say`, `edit` and `spawn` effects
 * are recorders — no Telegram, no process, no clock sleep.
 */
class DeployFlowTest {

    /** The recorder: what was said, what was edited, what landed, what spawned. */
    private inner class Rig(
        var announceLands: Long? = 101L,
        private val spawnThrows: Exception? = null,
        private val editWorks: Boolean = true,
        /** THE DURABLE JOB STATE: a spent slot's job is running by default. */
        private val durableBusy: Boolean = true,
        /** The pre-wave kill's verdict (false = a label survived). */
        private val clearWorks: Boolean = true,
    ) {
        val spoken = mutableListOf<Triple<String, Boolean, JsonObject?>>()
        val events = mutableListOf<String>() // the ORDER's witness: "edit"/"say"/"spawn" interleave
        val spawnedTargets = mutableListOf<Target>()
        val edits = mutableListOf<Triple<Long, String, JsonObject?>>()
        var clearCalls = 0

        val say: suspend (String, Boolean, JsonObject?) -> Long? = { text, loud, markup ->
            spoken.add(Triple(text, loud, markup))
            events.add("say:${text.take(24)}")
            announceLands
        }

        val edit: suspend (Long, String, JsonObject?) -> Boolean = { messageId, text, markup ->
            edits.add(Triple(messageId, text, markup))
            events.add("edit:$messageId")
            editWorks
        }

        val spawn: suspend (Target) -> Unit = { target ->
            events.add("spawn:$target")
            spawnThrows?.let { throw it }
            spawnedTargets += target
        }

        val busy: suspend (Target) -> Boolean = { durableBusy }

        val clearInFlight: suspend () -> Boolean = {
            clearCalls += 1
            events.add("clear")
            clearWorks
        }
    }

    private fun flow(rig: Rig, owner: Long? = OWNER): DeployFlow =
        DeployFlow(
            machine = DeployCommand(),
            say = rig.say,
            edit = rig.edit,
            spawn = rig.spawn,
            busy = rig.busy,
            clearInFlight = rig.clearInFlight,
            ownerUserId = { owner },
        )

    @Test
    fun theBareCardOffersFiveTargetsAndFiresNothing() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onText("", OWNER)
        assertEquals(1, rig.spoken.size)
        val (text, loud, markup) = rig.spoken.single()
        assertTrue(text.startsWith("🚀 <b>Deploy</b>"), text)
        assertTrue(text.contains("Tapping IS launching"), "the one-tap law is ON the card")
        assertEquals(false, loud)
        val row = markup!!.jsonObject["inline_keyboard"]!!.jsonArray[0].jsonArray
        assertEquals(5, row.size)
        assertEquals("dep:bot", row[0].jsonObject["callback_data"]!!.jsonPrimitive.content)
        assertEquals("dep:fork", row[1].jsonObject["callback_data"]!!.jsonPrimitive.content)
        assertEquals("dep:whatsapp", row[2].jsonObject["callback_data"]!!.jsonPrimitive.content)
        assertEquals("dep:brain", row[3].jsonObject["callback_data"]!!.jsonPrimitive.content)
        assertEquals("dep:all", row[4].jsonObject["callback_data"]!!.jsonPrimitive.content)
        // the retired go/no NEVER fires: a stale button just re-shows the card
        f.onTap("go", OWNER)
        f.onTap("no", OWNER)
        assertEquals(0, rig.spawnedTargets.size)
        assertEquals(DeployFlow.TARGETS_CARD, rig.spoken.last().first)
    }

    @Test
    fun aWhatsappTapFiresExactlyThatTarget() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("whatsapp", OWNER) // the tap IS the confirmation — no second step exists
        // the 📱 target's honesty: THIS daemon is never at stake, and the
        // card + the announce say so (the sibling ecosystem deploys alone)
        assertTrue(
            DeployFlow.TARGETS_CARD.contains("never touches THIS daemon"),
            "the card says the whatsdigest deploy is not touched, I stay alive",
        )
        assertTrue(
            DeployFlow.THE_ANNOUNCE_WHATSAPP.contains("THIS daemon is not touched"),
            "the announce says this daemon stays alive",
        )
        assertEquals(listOf(Target.WHATSAPP), rig.spawnedTargets)
        assertEquals(2, rig.spoken.size) // announce, spawned-note — no confirm card anywhere
        assertEquals(DeployFlow.THE_ANNOUNCE_WHATSAPP, rig.spoken[0].first)
        assertEquals(true, rig.spoken[0].second) // the door is LOUD
        // THE ORDER: the announce is in the record BEFORE the spawn ran
        assertEquals("say", rig.events[0].substringBefore(':'))
        assertEquals("spawn:WHATSAPP", rig.events[1])
    }

    @Test
    fun aBrainTapFiresExactlyThatTarget() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("brain", OWNER) // the tap IS the confirmation — no second step exists
        // the 🧠 target's honesty: THIS daemon is never at stake — the brief
        // memory/RAG outage degrades honestly and brain-mcp reconnects alone
        assertTrue(
            DeployFlow.THE_ANNOUNCE_BRAIN.contains("THIS daemon is not touched"),
            "the announce says this daemon stays alive",
        )
        assertEquals(listOf(Target.BRAIN), rig.spawnedTargets)
        assertEquals(2, rig.spoken.size) // announce, spawned-note — no confirm card anywhere
        assertEquals(DeployFlow.THE_ANNOUNCE_BRAIN, rig.spoken[0].first)
        assertEquals(true, rig.spoken[0].second) // the door is LOUD
        // THE ORDER: the announce is in the record BEFORE the spawn ran
        assertEquals("say", rig.events[0].substringBefore(':'))
        assertEquals("spawn:BRAIN", rig.events[1])
    }

    @Test
    fun aTargetTapFiresTheDoorImmediately() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("fork", OWNER) // the tap IS the confirmation — no second step exists
        // THE MIRROR'S HONEST ARC survives the one-tap law: the card's fork
        // row says build → the script closes ZCode ITSELF → swap → reopen
        assertTrue(DeployFlow.TARGETS_CARD.contains("closes ZCode on its own"), "the fork's honest arc is on the card")
        assertTrue(DeployFlow.THE_ANNOUNCE_FORK.contains("CLOSES ZCode"), "the announce says the close is automatic")
        assertEquals(listOf(Target.FORK), rig.spawnedTargets)
        assertEquals(2, rig.spoken.size) // announce, spawned-note — no confirm card anywhere
        assertEquals(DeployFlow.THE_ANNOUNCE_FORK, rig.spoken[0].first)
        assertEquals(true, rig.spoken[0].second) // the door is LOUD
        assertNull(rig.spoken[0].third)
        // THE ORDER: the announce is in the record BEFORE the spawn ran
        assertEquals("say", rig.events[0].substringBefore(':'))
        assertEquals("spawn:FORK", rig.events[1])
    }

    @Test
    fun aTargetTextFiresExactlyThatTarget() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onText("bot", OWNER)
        assertEquals(listOf(Target.BOT), rig.spawnedTargets)
        assertEquals(DeployFlow.THE_ANNOUNCE, rig.spoken[0].first)
    }

    @Test
    fun allSpawnsTheForkFirstThenBrainThenTheDaemonThenWhatsapp() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("all", OWNER)
        // the spawn ORDER is the survival law: fork's job is armed before
        // the daemon's deploy boots out this daemon; brain joins next (its
        // restart must also be armed before this daemon's own bootout);
        // WhatsApp is a sibling of everything and joins last
        assertEquals(listOf(Target.FORK, Target.BRAIN, Target.BOT, Target.WHATSAPP), rig.spawnedTargets)
        assertEquals(DeployFlow.THE_ANNOUNCE_ALL, rig.spoken[0].first)
        // THE KILL RIDES BETWEEN THE ANNOUNCE AND THE WAVE (3/12): the
        // phone hears the door before anything dies, and the four spawn in
        // the survival order after the in-flight jobs are cleared
        assertEquals("clear", rig.events[1])
        assertEquals("spawn:FORK", rig.events[2])
        assertEquals("spawn:BRAIN", rig.events[3])
        assertEquals("spawn:BOT", rig.events[4])
        assertEquals("spawn:WHATSAPP", rig.events[5])
    }

    @Test
    fun theStaleBothCardStillAnswersAsAll() = runTest {
        // THE OWNER'S RENAME (10/11): cards still living on the phone carry
        // dep:both — the alias keeps them honest (they fire ALL, silently
        // upgraded, never dead).
        val rig = Rig()
        val f = flow(rig)
        f.onTap("both", OWNER)
        assertEquals(listOf(Target.FORK, Target.BRAIN, Target.BOT, Target.WHATSAPP), rig.spawnedTargets)
        assertEquals(DeployFlow.THE_ANNOUNCE_ALL, rig.spoken[0].first)
    }

    @Test
    fun theButtonRowDiesOnTheCardTheTapCameFrom() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onText("", OWNER) // the card was born with id 101 (the say receipt)
        f.onTap("bot", OWNER)
        assertEquals(1, rig.edits.size)
        val (messageId, text, markup) = rig.edits.single()
        assertEquals(101L, messageId, "the edit targets the CARD's own born message")
        assertEquals("🚀 <b>Deploy</b>\n${DeployFlow.FLOWN_BOT}", text)
        assertNull(markup, "the keyboard is stripped — the row dies")
        // the edit lands BEFORE the announce: the row must be dead before anything kills this process
        assertEquals("edit:101", rig.events[1])
        assertEquals("say", rig.events[2].substringBefore(':'))
        assertEquals("spawn:BOT", rig.events[3])
    }

    @Test
    fun aFailedEditNeverBlocksTheDoor() = runTest {
        val rig = Rig(editWorks = false)
        val f = flow(rig)
        f.onText("", OWNER)
        f.onTap("fork", OWNER)
        assertEquals(1, rig.edits.size) // the edit was attempted and failed
        assertEquals(listOf(Target.FORK), rig.spawnedTargets, "best-effort: the deploy flies anyway")
    }

    @Test
    fun noCardEverBornMeansNoEditIsAttempted() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("bot", OWNER) // the card was never shown — nothing to strip
        assertEquals(0, rig.edits.size)
        assertEquals(listOf(Target.BOT), rig.spawnedTargets)
    }

    @Test
    fun anAnnounceThatDidNotLandRefusesTheSpawn() = runTest {
        val rig = Rig(announceLands = null) // shadow / dry-run / parked / failed — nothing flew
        val f = flow(rig)
        f.onTap("bot", OWNER)
        assertEquals(0, rig.spawnedTargets.size) // NO blind restarts
        val last = rig.spoken.last()
        assertTrue(last.first.startsWith("⚠️ I could not announce the deploy"), last.first)
        assertEquals(true, last.second) // the refusal is LOUD — the owner must learn why nothing happened
    }

    @Test
    fun aFailedLaunchLeavesTheShotFreeForTheHonestRetry() = runTest {
        val rig = Rig(spawnThrows = IllegalStateException("nohup missing"))
        val f = flow(rig)
        f.onTap("fork", OWNER)
        // the announce STILL flew first — the phone heard the door before the failure
        assertEquals(DeployFlow.THE_ANNOUNCE_FORK, rig.spoken[0].first)
        val last = rig.spoken.last()
        assertTrue(last.first.startsWith("❌ deploy:"), last.first)
        assertTrue(last.first.contains("nohup missing"))
        assertEquals(true, last.second) // LOUD
        // the retry: the same tap fires again (the shot was never spent)
        f.onTap("fork", OWNER)
        assertEquals(2, rig.events.count { it == "spawn:FORK" }, "a failed launch is not a spent one")
    }

    @Test
    fun aLandedLaunchRefusesItsOwnTargetButOthersFly() = runTest {
        // THE PER-TARGET LAW (the owner's 10/11 fix): ONE WhatsApp deploy
        // used to lock every target until process death — now the landed
        // launch spends only ITS OWN slot; the others answer on theirs.
        val rig = Rig()
        val f = flow(rig)
        f.onTap("bot", OWNER)
        assertEquals(1, rig.spawnedTargets.size)
        f.onTap("bot", OWNER) // the SAME target again — impatience
        assertEquals(1, rig.spawnedTargets.size, "STILL one — the spent target never fires twice")
        assertEquals(DeployFlow.IN_FLIGHT, rig.spoken.last().first)
        assertTrue(rig.spoken.last().first.contains("in flight"), "the honest refusal")
        // a DIFFERENT target flies freely — the WhatsApp deploy never blocks the fork
        f.onTap("fork", OWNER)
        assertEquals(listOf(Target.BOT, Target.FORK), rig.spawnedTargets)
    }

    @Test
    fun aNonOwnersTapIsRefusedWithZeroSpawns() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("bot", INTRUDER)
        assertEquals(0, rig.spawnedTargets.size)
        assertEquals(1, rig.spoken.size) // refusal only — no announce, no spawned-note
        assertEquals(DeployFlow.NOT_OWNER, rig.spoken.single().first)
        assertEquals(true, rig.spoken.single().second)
        // the owner's tap right after fires normally
        f.onTap("bot", OWNER)
        assertEquals(listOf(Target.BOT), rig.spawnedTargets)
    }

    @Test
    fun aConfigWithoutOwnerFailsClosedAtTheWiring() = runTest {
        val rig = Rig()
        val f = flow(rig, owner = null)
        f.onTap("bot", OWNER)
        assertEquals(0, rig.spawnedTargets.size)
        assertEquals(DeployFlow.NOT_OWNER, rig.spoken.single().first)
    }

    @Test
    fun tapsAndTextsRideTheSameDoor() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onText("fork", OWNER)
        assertEquals(listOf(Target.FORK), rig.spawnedTargets)
        // an unknown dep: word never spawns — the card again
        val rig2 = Rig()
        val f2 = flow(rig2)
        f2.onTap("maybe", OWNER)
        assertEquals(0, rig2.spawnedTargets.size)
        assertEquals(DeployFlow.TARGETS_CARD, rig2.spoken.single().first)
    }

    @Test
    fun theSpawnedNoteNamesTheLogTheOwnerCanFetch() = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("bot", OWNER)
        assertEquals(DeployFlow.SPAWNED, rig.spoken.last().first)
        assertTrue("deploy-daemon.log" in rig.spoken.last().first)
        assertNull(rig.spoken.last().third) // text-only — the door already flew
        // the fork's note names ITS OWN log — the two deploys never mix words
        val rig2 = Rig()
        val f2 = flow(rig2)
        f2.onTap("fork", OWNER)
        assertTrue("deploy-fork.log" in rig2.spoken.last().first)
    }

    // THE RICH PAIR (24/11): the card's native table body rides the rich
    // leg with its plain twin alongside; the pair owns the ladder, so [say]
    // is never retried behind it (a parked plain leg can never double-post).
    @Test
    fun theTargetsCardRidesTheRichPairWithItsPlainTwin() = runTest {
        val richBodies = mutableListOf<String>()
        val plainBodies = mutableListOf<String>()
        val sayCalls = mutableListOf<String>()
        val f = DeployFlow(
            machine = DeployCommand(),
            say = { text, _, _ -> sayCalls.add(text); 7L },
            sayPair = { rich, plain, _, _ ->
                richBodies.add(rich)
                plainBodies.add(plain)
                101L
            },
            spawn = { },
            busy = { false },
            clearInFlight = { true },
            ownerUserId = { OWNER },
        )
        f.onText("", OWNER)
        assertEquals(1, richBodies.size, "one rich card: $richBodies")
        assertTrue("<table bordered>" in richBodies.single(), richBodies.single())
        assertTrue("<td>🤖 Bot Kotlin</td>" in richBodies.single(), richBodies.single())
        assertTrue("<th>Target</th>" in richBodies.single(), richBodies.single())
        assertEquals(listOf(DeployFlow.TARGETS_CARD), plainBodies, "the plain twin rides along, byte for byte")
        assertEquals(0, sayCalls.size, "the pair owns the ladder — say is never a second post")
    }

    // 2026-12-03 — THE DURABLE JOB STATE: the 20-min slot is a fast path, not
    // the truth. A target whose job ended (or was killed with
    // `fleet deploy-stop`) launches again AT ONCE; only a running job refuses.

    @Test
    fun aSpentTargetWhoseJobEndedLaunchesAgainAtOnce(): Unit = runTest {
        val rig = Rig(durableBusy = false)
        val f = flow(rig)
        f.onTap("bot", OWNER)
        f.onTap("bot", OWNER) // the slot is spent, the JOB is gone
        assertEquals(listOf(Target.BOT, Target.BOT), rig.spawnedTargets)
    }

    @Test
    fun aSpentTargetWhoseJobStillRunsIsRefused(): Unit = runTest {
        val rig = Rig(durableBusy = true)
        val f = flow(rig)
        f.onTap("bot", OWNER)
        f.onTap("bot", OWNER)
        assertEquals(listOf(Target.BOT), rig.spawnedTargets, "one job, one launch")
        assertEquals(DeployFlow.IN_FLIGHT, rig.spoken.last().first)
    }

    // 2026-12-03 — THE OWNER'S FORCE-BY-DEFAULT LAW: deploy-all kills what is
    // in flight BEFORE it arms its four jobs, through the same kill
    // `fleet deploy-stop` runs. The announce flies first (the phone hears it
    // before anything dies), the kill next, then the wave.

    @Test
    fun deployAllClearsInFlightBeforeItsWave(): Unit = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("all", OWNER)
        assertEquals(1, rig.clearCalls)
        assertEquals("say", rig.events[0].substringBefore(':'))
        assertEquals("clear", rig.events[1])
        assertEquals("spawn:FORK", rig.events[2])
        assertEquals(listOf(Target.FORK, Target.BRAIN, Target.BOT, Target.WHATSAPP), rig.spawnedTargets)
    }

    @Test
    fun aSingleTargetNeverRunsTheWaveKill(): Unit = runTest {
        val rig = Rig()
        val f = flow(rig)
        f.onTap("fork", OWNER)
        assertEquals(0, rig.clearCalls, "the kill is the ALL wave's law — siblings are never touched")
    }

    @Test
    fun aSpentAllSlotStillLaunchesBecauseAllClears(): Unit = runTest {
        // the slot says InFlight after a landed wave; ALL's own law is to
        // clear and relaunch (the owner's 3/12 force-by-default)
        val rig = Rig()
        val f = flow(rig)
        f.onTap("all", OWNER)
        f.onTap("all", OWNER)
        assertEquals(2, rig.clearCalls)
        assertEquals(2, rig.spawnedTargets.count { it == Target.FORK })
    }

    @Test
    fun aFailedClearDoesNotBlockTheWaveTheSpawnGuardDecides(): Unit = runTest {
        val rig = Rig(clearWorks = false)
        val f = flow(rig)
        f.onTap("all", OWNER)
        assertEquals(1, rig.clearCalls)
        assertEquals(4, rig.spawnedTargets.size, "a failed kill is logged; the spawn guard is the last word")
    }

    private companion object {
        const val OWNER = 7L
        const val INTRUDER = 13L
    }
}
