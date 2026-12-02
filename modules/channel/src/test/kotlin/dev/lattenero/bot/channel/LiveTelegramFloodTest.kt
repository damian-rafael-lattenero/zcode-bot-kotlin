package dev.lattenero.bot.channel

import dev.lattenero.bot.transport.Cooldown
import dev.lattenero.bot.transport.TgApi
import dev.lattenero.bot.transport.TgConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The flood gates at LiveTelegram's edge (2/12): inside a 429 window no leg
 * spends a request — not the rich fallback (which used to spend the SECOND
 * call the rejection just warned about), not a delete; and a leg's own 429
 * still widens the shared window.
 */
class LiveTelegramFloodTest {

    private val cfg = TgConfig(token = "T", chatId = JsonPrimitive(42))
    private var requests = 0

    private fun engine(handler: MockRequestHandler): HttpClientEngineFactory<MockEngineConfig> =
        object : HttpClientEngineFactory<MockEngineConfig> {
            override fun create(block: MockEngineConfig.() -> Unit): HttpClientEngine =
                MockEngine(MockEngineConfig().apply(block).apply { addHandler(handler) })
        }

    @Test
    fun aFallbackNeverSpendsASecondCallInsideAnOpenWindow(): Unit = runTest {
        val cooldown = Cooldown(readFile = { null })
        val api = TgApi({ cfg }, engineFactory = engine {
            requests += 1
            if (requests == 1) {
                cooldown.extend(60) // another lane's 429 lands between the legs
                respond(
                    """{"ok":false,"error_code":400,"description":"RICH_MESSAGE_CONTENT_REQUIRED"}""",
                    HttpStatusCode.BadRequest,
                )
            } else {
                respond("""{"ok":true,"result":{"message_id":9}}""", HttpStatusCode.OK)
            }
        })
        val tg = LiveTelegram(api, cooldown)
        val blocks = listOf(buildJsonObject { put("type", "paragraph"); put("text", "hola") })
        assertNull(tg.sendRich(cfg, blocks), "the fallback is skipped inside the window")
        assertEquals(1, requests, "exactly the rich attempt — no second request")
        Unit
    }

    @Test
    fun aDeleteInsideTheWindowNeverReachesTheWire(): Unit = runTest {
        val cooldown = Cooldown(readFile = { null })
        cooldown.extend(60)
        val api = TgApi({ cfg }, engineFactory = engine {
            requests += 1
            respond("""{"ok":true,"result":true}""")
        })
        val tg = LiveTelegram(api, cooldown)
        assertFalse(tg.delete(cfg, 7), "a delete is a write: inside the window it skips")
        assertEquals(0, requests)
        Unit
    }

    @Test
    fun deletesOwn429WidensTheSharedWindow(): Unit = runTest {
        var nowSec = 1_000.0
        val cooldown = Cooldown(now = { nowSec }, readFile = { null })
        val api = TgApi({ cfg }, engineFactory = engine {
            requests += 1
            respond(
                """{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":30}}""",
                HttpStatusCode.TooManyRequests,
            )
        })
        val tg = LiveTelegram(api, cooldown)
        assertFalse(tg.delete(cfg, 7))
        nowSec += 10.0
        assertFalse(tg.delete(cfg, 8), "the widened window keeps the next write off the wire")
        assertEquals(1, requests)
        Unit
    }
}
