package dev.lattenero.bot.transport

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The budget at the wire: a refused write never reaches the network, and
 * reads (the poller's long-poll among them) never spend a write slot.
 */
class TgApiBudgetTest {

    private var now = 1_000L
    private var requests = 0

    private fun api(): TgApi {
        val factory = object : HttpClientEngineFactory<MockEngineConfig> {
            override fun create(block: MockEngineConfig.() -> Unit): HttpClientEngine =
                MockEngine(
                    MockEngineConfig().apply(block).apply {
                        addHandler {
                            requests += 1
                            respond("""{"ok":true,"result":true}""", HttpStatusCode.OK)
                        }
                    },
                )
        }
        val cfg = TgConfig(token = "T", chatId = JsonPrimitive(42))
        return TgApi({ cfg }, engineFactory = factory, writes = WriteBudget(2, 60_000L, clock = { now }))
    }

    @Test
    fun aWriteOverTheBudgetNeverReachesTheWire(): Unit = runTest {
        val api = api()
        api.call("sendMessage")
        api.call("editMessageText")
        assertFailsWith<WriteBudgetExceeded> { api.call("sendMessage") }
        assertEquals(2, requests, "the third write was refused BEFORE the wire")
        Unit
    }

    @Test
    fun readsAndThePollerDoNotSpendTheWriteBudget(): Unit = runTest {
        val api = api()
        api.call("getUpdates")
        api.call("getMe")
        api.call("answerCallbackQuery")
        api.call("sendMessage")
        api.call("sendMessage")
        assertFailsWith<WriteBudgetExceeded> { api.call("sendMessage") }
        assertEquals(5, requests, "the reads never spent a slot")
        Unit
    }
}
