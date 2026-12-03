package dev.lattenero.bot.transport

import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The send path (utils/http.py send/outbox_flush), exact: cooldown
 * pre-check → breaker around the (0,1,3) retry → tg-last-ph on success;
 * every failure lands in the outbox. The TgApi is a MockEngine — ZERO
 * real network — and what the tests pin is the ORDER of the gates and
 * the params on the wire.
 */
class SenderTest {

    @TempDir
    lateinit var dir: File

    private val clock = kotlin.time.TestTimeSource()
    private val cfg = TgConfig(token = "T0K", chatId = JsonPrimitive(555))
    private val requests = mutableListOf<HttpRequestData>()
    private var behavior: suspend MockRequestHandleScope.(Int) -> HttpResponseData = {
        respond("""{"ok": true, "result": {"message_id": 777}}""")
    }

    private val cooldownFile: File get() = File(dir, "tg-cooldown")
    private val outboxFile: File get() = File(dir, "outbox.json")
    private val lastPhFile: File get() = File(dir, "tg-last-ph")

    private fun sender(): Sender {
        val api = TgApi({ cfg }, engineFactory = mockEngineFactory { req ->
            requests.add(req)
            behavior(requests.size)
        })
        return Sender(
            api,
            Cooldown(readFile = { cooldownFile }, writeFile = { cooldownFile }),
            Outbox(outboxFile),
            LastPh({ lastPhFile }),
            TgBreaker(timeSource = clock),
        )
    }

    private fun body(n: Int): JsonObject =
        Json.parseToJsonElement((requests[n - 1].body as TextContent).text).jsonObject

    private fun parkedTexts(): List<String> =
        Json.parseToJsonElement(outboxFile.readText())
            .let { it as kotlinx.serialization.json.JsonArray }
            .map { (it as JsonObject)["text"]!!.jsonPrimitive.content }

    @Test
    fun notConfiguredNeverTouchesTheWire() = runTest {
        val r = sender().send(TgConfig(token = "", chatId = JsonPrimitive(1)), "x")
        assertIs<SendResult.NotConfigured>(r)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun thePoisonCapDropsAForeverRejectedItemAndTheRestStillGoOut() = runTest {
        // the 2/11 incident: the /steer hint carried a raw <texto> tag —
        // Telegram 400'd it EVERY time, the item cycled at the drain's
        // front, each pass counted as breaker failures → OPEN forever →
        // the WHOLE bot mute behind one usage hint. The cap drops it after
        // MAX_ITEM_ATTEMPTS rejections; the healthy items still go out.
        val poison = "🌀 /steer <texto> — redirigí el turno que corre"
        behavior = { n ->
            if (body(n)["text"]!!.jsonPrimitive.content == poison) {
                respond("""{"ok":false,"error_code":400,"description":"Bad Request: can't parse entities"}""", HttpStatusCode.BadRequest)
            } else {
                respond("""{"ok": true, "result": {"message_id": $n}}""")
            }
        }
        val s = sender()
        s.send(cfg, poison) // final 400 → Rejected → the outbox holds it
        s.send(cfg, "hola sano") // healthy — goes out directly, never queues
        // passes 1-4: the poison survives (attempts 1..4), nothing else queued
        repeat(4) { assertEquals(0, s.outboxFlush(cfg, pause = { })); assertTrue(parkedTexts().contains(poison)) }
        assertEquals(0, s.outboxFlush(cfg, pause = { })) // the 5th rejection drops it
        assertFalse(parkedTexts().contains(poison), "the poison is gone, the pipe is clean")
    }

    @Test
    fun anOutageParkBurnsNoAttempts() = runTest {
        // a cooldown/breaker park is NOT the item's fault (Telegram never
        // said no to the message) — the item re-queues with its attempts
        // untouched, ready for the window's lift
        cooldownFile.createNewFile()
        cooldownFile.setLastModified(System.currentTimeMillis() + 30_000)
        val s = sender()
        s.send(cfg, "durmiendo") // cooldown park → the outbox
        s.outboxFlush(cfg, pause = { }) // the drain parks it again — zero bump
        val box = Json.parseToJsonElement(outboxFile.readText()).jsonArray
        val attempts = (box[0] as JsonObject)["attempts"]
        assertTrue(attempts == null || attempts.jsonPrimitive.content == "0")
    }

    @Test
    fun theCooldownWindowParksWithoutBurningAnAttempt() = runTest {
        cooldownFile.createNewFile() // setLastModified on a missing file is a no-op
        cooldownFile.setLastModified(System.currentTimeMillis() + 30_000)
        val r = sender().send(cfg, "throttled")
        assertIs<SendResult.Parked>(r)
        assertTrue(requests.isEmpty(), "F83: parking beats burning attempts inside the window")
        assertEquals(listOf("throttled"), parkedTexts())
    }

    @Test
    fun theHappyPathSendsTheExactParamsAndNotesThePh() = runTest {
        val r = sender().send(cfg, "hola <b>mundo</b>")
        assertIs<SendResult.Sent>(r)
        assertEquals(777L, r.messageId)
        val b = body(1)
        assertEquals("https://api.telegram.org/botT0K/sendMessage", requests[0].url.toString())
        assertEquals(JsonPrimitive(555), b["chat_id"], "chat_id passes through with its file type")
        assertEquals("hola <b>mundo</b>", b["text"]!!.jsonPrimitive.content)
        assertEquals("HTML", b["parse_mode"]!!.jsonPrimitive.content)
        assertEquals(false, b["disable_notification"]!!.jsonPrimitive.content.toBoolean(), "loud_all=true default")
        assertEquals("777", lastPhFile.readText(), "F84b: the ll floats under the newest")
    }

    @Test
    fun loudIsTheNotificationGate() = runTest {
        sender().send(cfg, "a", loud = false)
        assertEquals(true, body(1)["disable_notification"]!!.jsonPrimitive.content.toBoolean())
        requests.clear()
        sender().send(cfg.copy(loudAll = false), "b") // loud=null → follows loud_all
        assertEquals(true, body(1)["disable_notification"]!!.jsonPrimitive.content.toBoolean())
        requests.clear()
        sender().send(cfg.copy(loudAll = false), "c", loud = true)
        assertEquals(false, body(1)["disable_notification"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun markupRidesAsAJsonStringExactlyLikePythonsDumps() = runTest {
        val markup = JsonObject(
            linkedMapOf(
                "inline_keyboard" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonArray(
                            listOf(
                                JsonObject(
                                    linkedMapOf("text" to JsonPrimitive("a"), "callback_data" to JsonPrimitive("x")),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        sender().send(cfg, "botones", markup = markup)
        assertEquals(
            """{"inline_keyboard": [[{"text": "a", "callback_data": "x"}]]}""",
            body(1)["reply_markup"]!!.jsonPrimitive.content,
            "params['reply_markup'] = json.dumps(markup) — a STRING inside the params",
        )
    }

    @Test
    fun overflowTextIsHtmlTruncatedToChReply() = runTest {
        sender().send(cfg, "x".repeat(5000))
        assertEquals(CH_REPLY, body(1)["text"]!!.jsonPrimitive.content.length)
    }

    @Test
    fun oneNetworkResetRetriesOnTheTableAndSends() = runTest {
        behavior = { n ->
            if (n == 1) throw IOException("connection reset") else respond("""{"result": {"message_id": 42}}""")
        }
        val r = sender().send(cfg, "after a reset")
        assertIs<SendResult.Sent>(r)
        assertEquals(42L, r.messageId)
        assertEquals(2, requests.size, "backoff 1 s, then the second attempt")
        assertEquals(1_000L, testScheduler.currentTime)
    }

    @Test
    fun exhaustedRetriesParkToTheOutbox() = runTest {
        behavior = { throw IOException("network down") }
        val r = sender().send(cfg, "the last word")
        assertIs<SendResult.Parked>(r)
        assertEquals(3, requests.size, "the (0,1,3) table: three attempts, no more")
        assertEquals(4_000L, testScheduler.currentTime)
        assertEquals(listOf("the last word"), parkedTexts())
    }

    @Test
    fun a429SetsTheSharedCooldownAndParksImmediately() = runTest {
        behavior = {
            respond(
                """{"ok": false, "description": "Too Many Requests", "parameters": {"retry_after": 7}}""",
                HttpStatusCode.TooManyRequests,
            )
        }
        val r = sender().send(cfg, "throttled away")
        assertIs<SendResult.Parked>(r)
        assertEquals(1, requests.size, "a 429 never retries — the outer catch extends the cooldown")
        assertEquals(0L, testScheduler.currentTime)
        assertTrue(
            cooldownFile.lastModified() >= System.currentTimeMillis() + 6_000,
            "the shared window now holds the server's 7 s demand",
        )
        assertEquals(listOf("throttled away"), parkedTexts())
    }

    @Test
    fun a4xxFailsFastToTheOutbox() = runTest {
        behavior = { respond("""{"ok": false, "description": "Bad Request"}""", HttpStatusCode.BadRequest) }
        val r = sender().send(cfg, "bad one")
        // 2/11: a 4xx is a REJECTION (Telegram said no to the PAYLOAD) —
        // the outbox holds it and the drain's poison cap counts it
        assertIs<SendResult.Rejected>(r)
        assertEquals(1, requests.size, "retrying a bad request is hammering with extra steps")
        assertEquals(listOf("bad one"), parkedTexts())
    }

    @Test
    fun aMissingMessageIdIsStillASendButNotesNoPh() = runTest {
        behavior = { respond("""{"ok": true}""") }
        val r = sender().send(cfg, "no id came back")
        assertIs<SendResult.Sent>(r)
        assertEquals(null, r.messageId, "Python's bare True — truthy, but nothing to float under")
        assertFalse(lastPhFile.exists())
    }

    @Test
    fun theBreakerOpensAfterFiveFailedSendsAndParksWithoutAsking() = runTest {
        behavior = { throw IOException("telegram is gone") }
        val s = sender()
        repeat(5) { assertIs<SendResult.Parked>(s.send(cfg, "fail $it")) }
        assertEquals("OPEN", s.breakerState)
        assertEquals(15, requests.size, "5 sends x 3 attempts")
        assertIs<SendResult.Parked>(s.send(cfg, "breaker says no"))
        assertEquals(15, requests.size, "the OPEN breaker rejects before the wire — to the outbox")
        assertEquals(6, parkedTexts().size)

        clock += TgBreaker.BREAKER_OPEN_S.seconds // the open window passes
        behavior = { respond("""{"result": {"message_id": 9}}""") }
        assertIs<SendResult.Sent>(s.send(cfg, "the probe"))
        assertEquals("HALF_OPEN", s.breakerState, "one clean send is not two")
        assertIs<SendResult.Sent>(s.send(cfg, "closed again"))
        assertEquals("CLOSED", s.breakerState)
    }

    @Test
    fun outboxFlushReplaysEachItemsOwnLoudness() = runTest {
        behavior = { throw IOException("down") }
        val s = sender()
        s.send(cfg, "callada", loud = false)
        s.send(cfg, "bien fuerte") // loud=null → loud_all=true
        assertEquals(2, parkedTexts().size)

        behavior = { respond("""{"result": {"message_id": 100}}""") }
        val ok = s.outboxFlush(cfg)
        assertEquals(2, ok)
        assertEquals("[]", outboxFile.readText(), "the box drained")
        assertEquals(true, body(7)["disable_notification"]!!.jsonPrimitive.content.toBoolean(), "the quiet one stays quiet")
        assertEquals(
            false,
            body(8)["disable_notification"]!!.jsonPrimitive.content.toBoolean(),
            "the loud one BUZZES on the drain — a parked 🔔 never loses its voice (24/11)",
        )
        assertEquals("100", lastPhFile.readText())
    }

    @Test
    fun outboxFlushPutsTheFailedOnesBackAtTheFront() = runTest {
        behavior = { throw IOException("down") }
        val s = sender()
        s.send(cfg, "primera")
        s.send(cfg, "segunda")

        // the flush's first send fails fast (4xx), the second goes out
        behavior = { n ->
            if (n == 7) respond("""{"ok": false, "description": "Bad Request"}""", HttpStatusCode.BadRequest)
            else respond("""{"result": {"message_id": 101}}""")
        }
        val ok = s.outboxFlush(cfg)
        assertEquals(1, ok)
        assertEquals(listOf("primera"), parkedTexts(), "the failed one is back, at the FRONT, alone")
    }

    @Test
    fun outboxFlushDrainsPacedNeverBackToBack() = runTest {
        behavior = { throw IOException("down") }
        val s = sender()
        s.send(cfg, "primera")
        s.send(cfg, "segunda")
        s.send(cfg, "tercera")

        behavior = { respond("""{"result": {"message_id": 100}}""") }
        var pauses = 0
        val ok = s.outboxFlush(cfg, pause = { pauses++ })
        assertEquals(3, ok)
        // one pause BETWEEN messages (n-1), none before the first nor
        // after the last — a paced drain, never a back-to-back burst
        assertEquals(2, pauses)
        assertEquals("[]", outboxFile.readText())
    }

    @Test
    fun outboxFlushStopsAtTheFirstParkAndRequeuesTheRestUntouched() = runTest {
        behavior = { throw IOException("down") }
        val s = sender()
        s.send(cfg, "primera")
        s.send(cfg, "segunda")
        s.send(cfg, "tercera")

        // the first flush send meets a 429: the window opens mid-drain —
        // the rest must not even be attempted (they would all park)
        behavior = {
            respond(
                """{"ok": false, "error_code": 429, "parameters": {"retry_after": 30}}""",
                HttpStatusCode.TooManyRequests,
            )
        }
        val requestsBefore = requests.size
        var pauses = 0
        val ok = s.outboxFlush(cfg, pause = { pauses++ })
        assertEquals(0, ok)
        assertEquals(requestsBefore + 1, requests.size, "exactly ONE flush attempt — no hammering into the window")
        assertEquals(0, pauses, "the first park stops the walk — the rest never even get a pause")
        assertEquals(listOf("primera", "segunda", "tercera"), parkedTexts(), "the whole pile back, in order")
    }

    @Test
    fun aParkedMessageReplaysWithItsButtons(): Unit = runTest {
        // 2/12: the outbox stored text only — every box parked through a
        // budget/burst window arrived buttonless (the missing 📸 rows).
        behavior = { throw IOException("down") }
        val s = sender()
        val markup = JsonObject(
            linkedMapOf(
                "inline_keyboard" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonArray(
                            listOf(
                                JsonObject(
                                    linkedMapOf(
                                        "text" to JsonPrimitive("PNG output"),
                                        "callback_data" to JsonPrimitive("png:7"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        s.send(cfg, "box con botones", markup = markup)
        behavior = { respond("""{"result": {"message_id": 100}}""") }
        assertEquals(1, s.outboxFlush(cfg, pause = {}))
        val replayed = assertNotNull(body(4)["reply_markup"], "the flushed message carries a keyboard")
        assertEquals(
            """{"inline_keyboard": [[{"text": "PNG output", "callback_data": "png:7"}]]}""",
            replayed.jsonPrimitive.content,
            "the parked message kept its keyboard",
        )
        Unit
    }

    @Test
    fun aSpentBudgetParksWithoutFailingTheBreaker(): Unit = runTest {
        // 2/12: a budget denial used to travel through the breaker — five
        // denials OPENED it, so every render parked long after the window
        // had room again. The pre-check keeps the local wall out of it.
        behavior = { respond("""{"result": {"message_id": 1}}""") }
        val api = TgApi(
            { cfg },
            engineFactory = mockEngineFactory { req ->
                requests.add(req)
                behavior(requests.size)
            },
            writes = WriteBudget(capacity = 1, windowMs = 60_000L),
        )
        val s = Sender(
            api,
            Cooldown(readFile = { cooldownFile }, writeFile = { cooldownFile }),
            Outbox(outboxFile),
            LastPh({ lastPhFile }),
            TgBreaker(timeSource = clock),
        )
        assertIs<SendResult.Sent>(s.send(cfg, "one"))
        assertIs<SendResult.Parked>(s.send(cfg, "two"))
        assertEquals(1, requests.size, "the spent budget never reached the wire")
        assertEquals("CLOSED", s.breakerState, "a local wall is not Telegram failing")
        Unit
    }

    @Test
    fun outboxFlushHaltsWhileTheCooldownWindowIsOpen(): Unit = runTest {
        // 2/12: the drain used to walk the whole pile inside an open window —
        // a park log and a file rewrite per item, every flush (2,467 in one
        // afternoon, zero requests). The window's expiry IS the resume signal.
        behavior = { throw IOException("down") }
        val s = sender()
        s.send(cfg, "primera")
        s.send(cfg, "segunda")
        assertEquals(2, parkedTexts().size)
        cooldownFile.createNewFile()
        cooldownFile.setLastModified(System.currentTimeMillis() + 60_000)
        val before = requests.size
        var pauses = 0
        assertEquals(0, s.outboxFlush(cfg, pause = { pauses++ }))
        assertEquals(before, requests.size, "no request inside the window")
        assertEquals(0, pauses, "no item is walked — the expiry resumes the drain")
        assertEquals(listOf("primera", "segunda"), parkedTexts(), "the pile stays whole")
        Unit
    }
}
