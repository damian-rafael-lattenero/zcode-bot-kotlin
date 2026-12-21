package dev.lattenero.bot.channel

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The bot's configured owner — the taps the suite sends come from him. */
private const val OWNER = 7L

/**
 * The taps' round-trip: qa:<sid>:<i> flies the respond frame and seals the
 * question honestly; qf:<sid> arms the NEXT line as the answer (one shot);
 * an Unavailable keeps everything armed for the retry. The fork's contract
 * (6993d7e8) is the frame's shape: kind + optionId/response echo for a
 * permission, action + content for the elicitation door.
 */
private val BOT_STATUS = """
    {"bot":{"id":"daemon-local","enabled":true},
     "context":{"workspacePath":"/tmp/ws","activeTaskId":null,"mode":"full_access"}}
""".trimIndent()

class QuestionsTapTest {

    private class FakeOps : ChannelOps {
        val responds = mutableListOf<ClientFrame.Respond>()
        var answer: RespondAnswer = RespondAnswer.Resolved
        val inbound = mutableListOf<String>()

        override suspend fun query(query: ChannelQuery): QueryAnswer =
            if (queryKind(query) == "botStatus") QueryAnswer.Ok(BOT_STATUS) else QueryAnswer.Failed("internal", "unused")

        override suspend fun sendInbound(
            text: String,
            messageId: String,
            receivedAt: Long,
            attachments: List<InboundAttachment>,
        ): InboundReceipt {
            inbound.add(text)
            return InboundReceipt.FIRED
        }

        override suspend fun sendInboundAwait(
            text: String,
            messageId: String,
            receivedAt: Long,
            bindTaskId: String?,
        ): InboundAnswer =
            InboundAnswer.Answered(duplicate = false, replies = emptyList())

        override suspend fun enqueueInbound(text: String, messageId: String, receivedAt: Long): Int = 1

        override suspend fun subscribe(taskId: String, workspacePath: String) {}

        override suspend fun respondQuestion(frame: ClientFrame.Respond): RespondAnswer {
            responds.add(frame)
            return answer
        }
    }

    private class Seams {
        val sent = mutableListOf<String>()
        val edits = mutableListOf<Pair<Long, String>>()

        fun board(): QuestionBoard = QuestionBoard(
            sendQuestion = { text, _ ->
                sent.add(text)
                7L
            },
            editQuestion = { mid, text, _ -> edits.add(mid to text) },
        )
    }

    private val permEvent = """
        {"type":"permission_request","taskId":"task-q","requestId":"rq1","description":"¿corro?",
         "options":[{"optionId":"allow","name":"Permitir","response":{"decision":"allow"}},
                    {"optionId":"deny","name":"Denegar","response":{"decision":"deny"}}]}
    """.trimIndent()

    private val askUserQuestionEvent = """
        {"type":"elicitation_request","taskId":"task-q","requestId":"rq2","questions":[
           {"question":"¿qué base?","options":[{"value":"main","label":"main"}]}]}
    """.trimIndent()

    private fun commands(ops: FakeOps, board: QuestionBoard): BotCommands =
        BotCommands(
            ops,
            LiveHub(),
            daemonReset = { "" },
            ownerUserId = { OWNER },
            history = object : TasksHistory {
                override suspend fun ctxTasks(limit: Int) = emptyList<TaskRow>()
                override suspend fun modelSelection(sid: String): ModelSel? = null
                override suspend fun freshestTask(workspacePath: String): TaskRow? = null
                override suspend fun taskAlive(sid: String) = true
            },
            board = board,
        )

    private suspend fun feed(board: QuestionBoard, json: String) {
        board.onStreamEvent(
            ServerFrame.StreamEvent("task-q", 1, 0, Json.parseToJsonElement(json).jsonObject),
        )
    }

    @Test
    fun permissionTapFliesOptionIdAndResponseEchoAndSeals() = runBlocking {
        val ops = FakeOps()
        val seams = Seams()
        val board = seams.board()
        val cmds = commands(ops, board)
        feed(board, permEvent)

        val reply = cmds.onCallback("qa:q1:1", 99, OWNER)
        assertEquals(1, ops.responds.size)
        val frame = ops.responds[0]
        assertEquals("permission", frame.kind)
        assertEquals("task-q", frame.taskId)
        assertEquals("deny", frame.optionId)
        assertEquals("""{"decision":"deny"}""", frame.response.toString())
        assertEquals("tg-99-qa", frame.messageId)
        assertNull(reply) // the edit IS the feedback
        assertNull(board.byShortId("q1")) // sealed: a second tap misses honestly
        assertEquals(1, seams.sent.size) // the question reached the phone exactly once
    }

    @Test
    fun staleTapSaysSo() = runBlocking {
        val cmds = commands(FakeOps(), Seams().board())
        val reply = cmds.onCallback("qa:zz:0", 1, OWNER)
        assertEquals("⏳ That question is no longer pending.", reply?.text)
    }

    @Test
    fun failedTapSealsWithTheHostsVerbatimError() = runBlocking {
        val ops = FakeOps()
        val seams = Seams()
        val board = seams.board()
        val cmds = commands(ops, board)
        feed(board, permEvent)
        ops.answer = RespondAnswer.Failed("already_resolved", "interaction ya resuelta")

        assertNull(cmds.onCallback("qa:q1:0", 5, OWNER))
        assertEquals(7L to "⚠️ The tap did not go in (already_resolved): interaction ya resuelta", seams.edits.single())
        assertNull(board.byShortId("q1"))
    }

    @Test
    // `: Unit` (the assertNotNull law): a non-void @Test never runs in Jupiter
    fun unavailableKeepsTheQuestionArmed(): Unit = runBlocking {
        val ops = FakeOps()
        val board = Seams().board()
        val cmds = commands(ops, board)
        feed(board, permEvent)
        ops.answer = RespondAnswer.Unavailable

        val reply = cmds.onCallback("qa:q1:0", 5, OWNER)
        assertTrue(reply?.text?.contains("channel") == true)
        assertNotNull(board.byShortId("q1")) // armed: the owner retries
    }

    @Test
    fun planTapFliesTheElicitationDoorWithAcceptAndDecline() = runBlocking {
        val ops = FakeOps()
        val board = Seams().board()
        val cmds = commands(ops, board)
        feed(
            board,
            """{"type":"elicitation_request","taskId":"task-q","requestId":"rq3",
               "schema":{"interaction":"plan_approval","plan":"1"},"message":"?"}""",
        )

        cmds.onCallback("qa:q1:0", 7, OWNER)
        assertEquals("plan", ops.responds[0].kind)
        assertEquals("accept", ops.responds[0].action)
        // The fork's plan door reads the answer OUT of content: a bare accept
        // resolved as a DENY live (24/11) — the approve must carry it.
        assertEquals(
            "approve",
            (ops.responds[0].content?.get("answer") as? kotlinx.serialization.json.JsonPrimitive)?.content,
        )

        ops.responds.clear()
        feed(
            board,
            """{"type":"elicitation_request","taskId":"task-q","requestId":"rq4",
               "schema":{"interaction":"plan_approval","plan":"2"},"message":"?"}""",
        ) // q2 — a FRESH requestId so the dedupe lets the decline tap live
        cmds.onCallback("qa:q2:1", 8, OWNER)
        assertEquals("plan", ops.responds[0].kind)
        assertEquals("decline", ops.responds[0].action)
        assertNull(ops.responds[0].content) // a decline needs no answer payload
    }

    @Test
    fun askUserQuestionEventSendsNoCardAndItsTapMissesHonestly(): Unit = runBlocking {
        val ops = FakeOps()
        val seams = Seams()
        val board = seams.board()
        val cmds = commands(ops, board)
        feed(board, askUserQuestionEvent)
        assertEquals(0, seams.sent.size) // the AskUserQuestion card is never mirrored (deleted 20/12)
        assertEquals(0, ops.responds.size)
        assertEquals("⏳ That question is no longer pending.", cmds.onCallback("qa:q1:0", 5, OWNER)?.text)
    }
}
