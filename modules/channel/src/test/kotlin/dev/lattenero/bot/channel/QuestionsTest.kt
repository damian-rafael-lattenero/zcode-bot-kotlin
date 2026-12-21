package dev.lattenero.bot.channel

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The question's pure core + the board's lifecycle (the answer round-trip,
 * the owner's phone answers everything). The parse reads the fork's OWN
 * event shapes; the board pins the registry's laws: dedupe by requestId,
 * the short-id cap, the honest seals, the mid-less degrade.
 */
class QuestionsTest {

    private fun ev(json: String): JsonObject = Json.parseToJsonElement(json) as JsonObject

    // ---- parseQuestionEvent: the fork's three shapes ----

    @Test
    fun permissionParsesOptionsWithTheirResponsesAndDenyMark() {
        val q = parseQuestionEvent(
            ev(
                """{"type":"permission_request","taskId":"t1","requestId":"r1",
                   "description":"run rm -rf?","options":[
                     {"optionId":"allow","name":"Permitir","response":{"decision":"allow"}},
                     {"optionId":"deny","name":"Denegar","response":{"decision":"deny"}}]}""",
            ),
        )!!
        assertEquals("permission", q.kind)
        assertEquals("t1", q.taskId)
        assertEquals("run rm -rf?", q.title)
        assertEquals(2, q.options.size)
        assertEquals("Permitir", q.options[0].label)
        assertEquals(
            "deny",
            q.options[1].response?.get("decision")?.let { (it as JsonPrimitive).content },
        )
        assertTrue(q.options[1].isDeny)
        assertFalse(q.options[0].isDeny)
    }

    @Test
    fun permissionWithoutOptionsGrowsTheHonestSyntheticPair() {
        val q = parseQuestionEvent(
            ev("""{"type":"permission_request","taskId":"t1","requestId":"r1","title":"?"}"""),
        )!!
        assertEquals(listOf("allow", "deny"), q.options.map { it.optionId })
        assertTrue(q.options[1].isDeny)
    }

    @Test
    fun missingRequestIdIsNotAQuestion() {
        assertNull(parseQuestionEvent(ev("""{"type":"permission_request","taskId":"t1"}""")))
        assertNull(parseQuestionEvent(ev("""{"type":"tool_updated","taskId":"t1","requestId":"r1"}""")))
    }

    @Test
    fun askUserQuestionElicitationIsNeverMirrored(): Unit = runBlocking {
        // The owner's order (20/12): the model's AskUserQuestion questionnaire
        // parses to null and the board sends nothing.
        val event = ev(
            """{"type":"elicitation_request","taskId":"t1","requestId":"r2","questions":[
                 {"question":"¿qué base?","header":"Elegí","options":[
                   {"value":"main","label":"main"},{"value":"dev","label":"dev"}]}]}""",
        )
        assertNull(parseQuestionEvent(event))
        val seams = Seams()
        val board = seams.board()
        val frame = ServerFrame.StreamEvent("t1", 1, 0, event)
        assertNull(board.onStreamEvent(frame))
        assertEquals(0, seams.sent.size)
    }

    @Test
    fun planApprovalRidesTheElicitationDoor() {
        val q = parseQuestionEvent(
            ev(
                """{"type":"elicitation_request","taskId":"t1","requestId":"r3",
                   "schema":{"interaction":"plan_approval","plan":"1. hacer cosas"},
                   "message":"¿Apruebo?"}""",
            ),
        )!!
        assertEquals("plan", q.kind)
        assertEquals("1. hacer cosas", q.plan)
        assertEquals(listOf("approve", "decline"), q.options.map { it.optionId })
    }

    // ---- the render: keyboard + content ----

    @Test
    fun keyboardTapsCarryTheShortIdAndNoResponderArm() {
        val plan = PendingQuestion(
            "t1",
            "r1",
            "plan",
            "📋 Plan to approve",
            "?",
            listOf(QuestionOption("approve", "✅ Approve the plan"), QuestionOption("decline", "❌ Reject")),
        )
        val rows = questionKeyboard("q7", plan).toString()
        assertTrue("qa:q7:0" in rows)
        assertTrue("qa:q7:1" in rows)
        assertFalse("qf:q7" in rows)
        assertFalse("qs:q7" in rows)
    }

    // ---- the board: registry laws ----

    private fun questionFrame(requestId: String, taskId: String = "t1"): ServerFrame.StreamEvent =
        ServerFrame.StreamEvent(
            taskId = taskId,
            seq = 1,
            at = 0,
            event = ev("""{"type":"permission_request","taskId":"$taskId","requestId":"$requestId","title":"?"}"""),
        )

    private class Seams {
        val sent = mutableListOf<String>()
        val edits = mutableListOf<Pair<Long, String>>()
        var nextMid: Long? = 5L

        fun board(store: QuestionBoardStore? = null): QuestionBoard = QuestionBoard(
            sendQuestion = { text, _ ->
                sent.add(text)
                nextMid
            },
            editQuestion = { mid, text, _ -> edits.add(mid to text) },
            store = store,
        )
    }

    @Test
    fun theBoardSendsOnceAndDedupesByRequestId() = runBlocking {
        val seams = Seams()
        val board = seams.board()
        assertNotNull(board.onStreamEvent(questionFrame("r1")))
        assertEquals(1, seams.sent.size)
        assertNull(board.onStreamEvent(questionFrame("r1"))) // the fork's replay: no second message
        assertEquals(1, seams.sent.size)
    }

    @Test
    fun resolveEditsTheRememberedMessageAndDropsTheEntry() = runBlocking {
        val seams = Seams()
        val board = seams.board()
        board.onStreamEvent(questionFrame("r1"))
        board.resolve("q1", "✅ Respondido: <b>Permitir</b>")
        assertEquals(listOf(5L to "✅ Respondido: <b>Permitir</b>"), seams.edits)
        assertNull(board.byShortId("q1"))
        board.resolve("q1", "otra vez") // a late resolve is a no-op — the entry is gone
        assertEquals(1, seams.edits.size)
    }

    @Test
    fun unsendMessageStillRegistersAndSealsQuietly() = runBlocking {
        val seams = Seams()
        seams.nextMid = null
        val board = seams.board()
        board.onStreamEvent(questionFrame("r1"))
        assertEquals(0L, board.byShortId("q1")?.mid)
        board.resolve("q1", "x") // mid=0 → no edit, no crash
        assertEquals(0, seams.edits.size)
    }

    @Test
    // `: Unit` is the LAW: kotlin.test's assertNotNull RETURNS the value, so a
    // bare last expression makes this test non-void and Jupiter silently skips it
    fun resolveTaskSealsEveryPendingQuestionOfTheTask(): Unit = runBlocking {
        val seams = Seams()
        val board = seams.board()
        board.onStreamEvent(questionFrame("r1"))
        board.onStreamEvent(questionFrame("r2", taskId = "t2"))
        board.resolveTask("t1", "⌛")
        assertNull(board.byShortId("q1"))
        assertNotNull(board.byShortId("q2"))
    }

    @Test
    fun resolveByRequestIdSealsThePhonesMessageToo() = runBlocking {
        val seams = Seams()
        val board = seams.board()
        board.onStreamEvent(questionFrame("r1"))
        board.resolveByRequestId("r1", "✅ Respondido desde la app.")
        assertEquals(1, seams.edits.size)
        assertNull(board.byShortId("q1"))
    }

    @Test
    // `: Unit` (the assertNotNull law): a non-void @Test never runs in Jupiter
    fun theRegistryCapEvictsTheOldest(): Unit = runBlocking {
        val seams = Seams()
        val board = seams.board()
        for (i in 1..QuestionBoard.REGISTRY_CAP + 1) {
            board.onStreamEvent(questionFrame("r$i"))
        }
        assertNull(board.byShortId("q1")) // the eldest evicted
        assertNotNull(board.byShortId("q${QuestionBoard.REGISTRY_CAP + 1}"))
    }

    @Test
    // `: Unit` (the assertNotNull law): a non-void @Test never runs in Jupiter
    fun theCapEvictionSealsTheEldestCardInsteadOfLeavingItArmed(): Unit = runBlocking {
        val seams = Seams()
        val board = seams.board()
        for (i in 1..QuestionBoard.REGISTRY_CAP + 1) {
            board.onStreamEvent(questionFrame("r$i"))
        }
        assertNull(board.byShortId("q1")) // the eldest evicted...
        // ...and its card DIED on screen (4/11: the armed dead button answered «no longer pending»)
        assertEquals(listOf(5L to QuestionBoard.EVICTION_TEXT), seams.edits)
    }

    @Test
    fun theEvictionOfAnUnsentCardStaysQuiet(): Unit = runBlocking {
        val seams = Seams()
        seams.nextMid = null
        val board = seams.board()
        for (i in 1..QuestionBoard.REGISTRY_CAP + 1) {
            board.onStreamEvent(questionFrame("r$i"))
        }
        assertNull(board.byShortId("q1"))
        assertEquals(0, seams.edits.size) // mid=0 → no edit, no crash (resolve's own law)
    }

    // ---- the board's persistence: the restart's memory (4/11's dead cards) ----

    /** The seam's fake: the snapshot IS the file — one board's saves are the next board's load. */
    private class MemoryStore : QuestionBoardStore {
        var snapshot: Map<String, PendingQuestion> = emptyMap()
        override fun load(): Map<String, PendingQuestion> = snapshot
        override fun save(entries: Map<String, PendingQuestion>) {
            snapshot = entries
        }
    }

    @Test
    fun theBoardRoundTripsThroughTheStoreAndTheOldCardStaysLive(): Unit = runBlocking {
        val store = MemoryStore()
        val a = Seams().board(store)
        a.onStreamEvent(questionFrame("r1"))
        a.onStreamEvent(questionFrame("r2"))
        assertEquals(setOf("q1", "q2"), store.snapshot.keys)
        assertEquals(5L, store.snapshot["q1"]?.mid) // the send's mid is part of the persisted state

        // the RESTARTED board (same store, fresh seams): the old cards keep working
        val seamsB = Seams()
        val b = seamsB.board(store)
        assertNotNull(b.byShortId("q1"))
        // the fork's re-announcement DEDUPES into the old card — no second message, no re-issue
        assertNull(b.onStreamEvent(questionFrame("r1")))
        assertEquals(0, seamsB.sent.size)
        // a tap on the OLD shortId resolves through the EXISTING path, at the OLD message id
        b.resolve("q1", "✅")
        assertNull(b.byShortId("q1"))
        assertEquals(listOf(5L to "✅"), seamsB.edits)
        assertFalse("q1" in store.snapshot) // the removal persisted too
    }

    @Test
    fun theReloadedBoardNeverReissuesALoadedShortId(): Unit = runBlocking {
        val store = MemoryStore()
        val a = Seams().board(store)
        a.onStreamEvent(questionFrame("r1"))
        a.onStreamEvent(questionFrame("r2"))
        val seamsB = Seams()
        val b = seamsB.board(store)
        assertNotNull(b.onStreamEvent(questionFrame("r3")))
        assertEquals("q3", store.snapshot.keys.last()) // the NEW question took the NEXT id — q1/q2 keep theirs
        assertEquals(1, seamsB.sent.size) // and it is the ONLY new card
    }

    @Test
    fun theCapEvictionLeavesTheStoreToo(): Unit = runBlocking {
        val store = MemoryStore()
        val board = Seams().board(store)
        for (i in 1..QuestionBoard.REGISTRY_CAP + 1) {
            board.onStreamEvent(questionFrame("r$i"))
        }
        assertFalse("q1" in store.snapshot) // the file reflects the removal (the eviction's disk shadow)
        assertEquals(QuestionBoard.REGISTRY_CAP, store.snapshot.size)
    }

    @Test
    fun aLegacyElicitationEntryInTheStoreIsNeverReArmed(): Unit = runBlocking {
        val store = MemoryStore()
        store.snapshot = mapOf(
            "q1" to PendingQuestion("t1", "r1", "elicitation", "❓", "old question", emptyList(), mid = 5L),
            "q2" to PendingQuestion("t1", "r2", "permission", "🔐", "?", emptyList(), mid = 6L),
        )
        val fresh = Seams().board(store)
        assertNull(fresh.byShortId("q1")) // the old AskUserQuestion card is dropped at boot
        assertNotNull(fresh.byShortId("q2")) // permission cards keep working
    }

    // ---- the any-task law (14/11): WHICH task and WHICH subagent asked ----

    @Test
    fun aSubagentOriginTagRidesTheParsedQuestionAndTheCard() {
        val q = parseQuestionEvent(
            ev(
                """{"type":"permission_request","taskId":"t1","requestId":"r9","title":"¿sigo?",
                   "origin":{"kind":"subagent","agentId":"a1","agentType":"general-purpose",
                             "childSessionId":"sess_subagent_a1","parentSessionId":"t1",
                             "description":"audit the migrations"}}""",
            ),
        )!!
        assertEquals("general-purpose · audit the migrations", q.originLabel)
        val text = questionText(q)
        assertTrue("🤖 subagent: general-purpose · audit the migrations" in text)
    }

    @Test
    fun anUnknownOriginShapeIsSilence() {
        val q = parseQuestionEvent(
            ev(
                """{"type":"permission_request","taskId":"t1","requestId":"r10","title":"?",
                   "origin":{"kind":"somethingElse","agentType":"x"}}""",
            ),
        )!!
        assertNull(q.originLabel) // the additive law: a foreign origin renders nothing
    }

    @Test
    fun theTaskTitleRidesTheCardAndTheBoard() = runBlocking {
        val seams = Seams()
        val board = seams.board()
        board.onStreamEvent(questionFrame("rt"), taskTitle = "kap — the detekt laws")
        assertTrue("📋 kap — the detekt laws" in seams.sent.single())
        assertEquals("kap — the detekt laws", board.byShortId("q1")?.taskTitle)
    }

    @Test
    fun pendingTaskIdsListsEveryTaskWithALiveQuestion() = runBlocking {
        val board = Seams().board()
        board.onStreamEvent(questionFrame("ra", taskId = "t1"))
        board.onStreamEvent(questionFrame("rb", taskId = "t2"))
        assertEquals(setOf("t1", "t2"), board.pendingTaskIds())
        board.resolveByRequestId("ra", "✅ Respondido desde la app.")
        assertEquals(setOf("t2"), board.pendingTaskIds())
    }

    // (the AskUserQuestion and multi-select tests were deleted 20/12 with the feature)
}
