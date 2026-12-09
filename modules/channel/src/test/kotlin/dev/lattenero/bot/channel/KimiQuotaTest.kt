package dev.lattenero.bot.channel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Kimi rung (owner's order, 9/12): the parser pins the endpoint's REAL
 * shape (measured live against the plan's key — the ratio pools, the legacy
 * counts, and the month-code breakdown), the render pins the card's copy,
 * thresholds and the free-share vocabulary, the rule pick pins that a z.ai
 * or OpenCode provider can NEVER be served the Kimi meter, and the
 * composition pins the honest null (and the rethrown cancellation) on every
 * failure. Fake keys and fixtures only — the real endpoint is never hit.
 */
class KimiQuotaTest {

    /** The endpoint's REAL shape (fabricated values, the measured field names). */
    private val endpointJson = """
        {"limits":[
          {"window":{"duration":300,"timeUnit":"TIME_UNIT_MINUTE"},
           "detail":{"limit":"100","used":"32","remaining":"68","resetTime":"2026-12-09T14:45:55.971043Z"}}],
         "usages":{
           "limit_5h":{"used_ratio":0.3174,"reset_time":"2026-12-09T14:45:54Z"},
           "limit_month_total":{"used_ratio":0.699,"reset_time":"2027-01-03T00:00:00Z"},
           "limit_month_code":{"used_ratio":0.699,"reset_time":"2027-01-03T00:00:00Z"}}}
    """.trimIndent()

    /** provider_config.json's REAL shape, a FAKE key; the intl rule carries no baseUrl. */
    private val providerJson = """
        {"schemaVersion":1,"config":{"providerConfigRules":{"providerRules":[
          {"providerId":"account:zai-start-plan","config":{"access":{"type":"zai"}}},
          {"providerId":"opencode-go-chat","config":{
            "access":{"type":"api-key","apiKey":"sk-fake-open-code-key"},
            "api":{"type":"openai-chat-completions","baseUrl":"https://opencode.ai/zen/go/v1"}}},
          {"providerId":"kimi-code-intl","templateId":"kimi-code-intl","config":{
            "group":"standard-personal",
            "access":{"type":"api-key","apiKey":"sk-kimi-fake-key"},
            "personalModelIds":[],"modelOrder":["k3.1-pro"]}},
          {"providerId":"kimi-code-cn","config":{
            "access":{"type":"api-key","apiKey":"sk-kimi-fake-cn-key"},
            "api":{"type":"openai-chat-completions","baseUrl":"https://api.kimi.com/coding/v1"}}}
        ]}}}
    """.trimIndent()

    /** Fixed «now»: 9/12 12:00 UTC — the card's reset clocks become deterministic. */
    private val nowMs = Instant.parse("2026-12-09T12:00:00Z").toEpochMilli()

    // ── parse: the endpoint's shape ──

    @Test
    fun parserReadsTheRatioPoolsInTheProvidersLadder() {
        val usage = assertNotNull(KimiQuota.parse(endpointJson))
        assertEquals(
            listOf("limit_5h", "limit_month_total", "limit_month_code"),
            usage.windows.map { it.name },
        )
        val five = usage.windows[0]
        assertEquals(31.74, five.usedPercent, 0.0001, "used_ratio is scaled to the card's used percent")
        assertEquals(Instant.parse("2026-12-09T14:45:54Z").toEpochMilli(), five.resetMs)
    }

    @Test
    fun parserFallsBackToTheLegacyCountsWhenNoRatioPoolIsUsable() {
        val usage = assertNotNull(
            KimiQuota.parse(
                """{"limits":[{"window":{"duration":300,"timeUnit":"TIME_UNIT_MINUTE"},
                   "detail":{"limit":"200","used":"139","remaining":"61","resetTime":"2026-12-09T13:33:02Z"}}]}""",
            ),
        )
        assertEquals(listOf("limit_5h"), usage.windows.map { it.name }, "300 minutes names its own 5-hour pool")
        assertEquals(69.5, usage.windows[0].usedPercent, 0.0001, "139/200 used — the counts answer the ratio's question")
        assertNotNull(usage.windows[0].resetMs)
    }

    @Test
    fun parserAnswersNullOnEveryUnusableShape() {
        assertNull(KimiQuota.parse("not json"))
        assertNull(KimiQuota.parse("""{"usages":{}}"""), "no pools → no data")
        assertNull(KimiQuota.parse("""{"usages":{"limit_5h":{}}}"""), "a pool without used_ratio is not a row")
        assertNull(KimiQuota.parse("""{"data":{}}"""), "no usages and no limits")
        assertNull(
            KimiQuota.parse("""{"limits":[{"window":{"duration":300},"detail":{"limit":"0","used":"0"}}]}"""),
            "a zero limit is not a meter — never a division by zero",
        )
    }

    // ── render: the card ──

    @Test
    fun renderSpeaksTheKimiPoolsByteExact() {
        val text = KimiQuota.render(
            assertNotNull(KimiQuota.parse(endpointJson)),
            nowMs = nowMs,
            zone = ZoneId.of("UTC"),
        )
        assertEquals(
            """
            📊 <b>Kimi Code</b>
            ⏱ 5 hours: 68.26% libre · resets 14:45
            🗓 Monthly: 30.1% libre · resets 03/01 00:00
            """.trimIndent(),
            text,
        )
    }

    @Test
    fun renderShowsTheCodeBreakdownOnlyWhenItDiffers() {
        fun card(total: Double, code: Double): String =
            KimiQuota.render(
                KimiQuota.Usage(
                    listOf(
                        KimiQuota.Window("limit_month_total", total, null),
                        KimiQuota.Window("limit_month_code", code, null),
                    ),
                ),
                nowMs = nowMs,
            )
        assertFalse("🧩 Code" in card(50.0, 50.0), "an equal Code share is noise, not news")
        assertTrue("🧩 Code: 30% libre" in card(50.0, 70.0), "a differing Code share is the breakdown")
    }

    @Test
    fun renderBoundaryAtSeventyFiveAndOneHundred() {
        fun line(used: Double): String =
            KimiQuota.render(
                KimiQuota.Usage(listOf(KimiQuota.Window("limit_week", used, null))),
                nowMs = nowMs,
            )
        assertFalse("⚠️" in line(74.0), "74% used (26% libre) stays calm")
        assertTrue("⚠️" in line(75.0), "75% used carries the alert (the /quota card's law)")
        assertTrue("⛔" in line(100.0), "100% used is the hard stop")
        assertFalse("⚠️" in line(100.0), "⛔ replaces ⚠️ instead of stacking")
    }

    @Test
    fun renderNamesAnUnknownLegacyWindowByItsHours() {
        val text = KimiQuota.render(
            assertNotNull(
                KimiQuota.parse(
                    """{"limits":[{"window":{"duration":2,"timeUnit":"TIME_UNIT_HOUR"},
                       "detail":{"limit":"10","used":"3","resetTime":"2026-12-09T18:00:00Z"}}]}""",
                ),
            ),
            nowMs = nowMs,
            zone = ZoneId.of("UTC"),
        )
        assertTrue("🔒 2 hours: 70% libre · resets 18:00" in text, text)
    }

    // ── the rule pick: provider → meter ──

    @Test
    fun theKimiProviderIsRecognizedAndTheForeignOnesAreNot() {
        assertTrue(KimiQuota.isKimiProvider(providerJson, "kimi-code-intl"))
        assertTrue(KimiQuota.isKimiProvider(providerJson, "kimi-code-cn"))
        assertFalse(KimiQuota.isKimiProvider(providerJson, "opencode-go-chat"))
        assertFalse(KimiQuota.isKimiProvider(providerJson, "account:zai-start-plan"))
        assertFalse(KimiQuota.isKimiProvider(providerJson, null), "no conversation → no guess")
        assertTrue(
            KimiQuota.isKimiProvider(providerJson, "kimi-code-renamed"),
            "a kimi-named id without an exact rule falls back to the family — never to z.ai",
        )
    }

    @Test
    fun resolveUsesTheTemplatesHostWhenTheRuleCarriesNoBaseUrl() {
        val target = assertNotNull(KimiQuota.resolve(providerJson, "kimi-code-intl"))
        assertEquals("https://api.kimi.ai/coding/v1/usages", target.url)
        assertEquals("sk-kimi-fake-key", target.key)
        assertEquals(KimiQuota.LABEL, target.plan)
    }

    @Test
    fun resolveHonorsAConfiguredBaseUrl() {
        val target = assertNotNull(KimiQuota.resolve(providerJson, "kimi-code-cn"))
        assertEquals("https://api.kimi.com/coding/v1/usages", target.url)
    }

    @Test
    fun resolveRefusesEveryForeignProvider() {
        assertNull(KimiQuota.resolve(providerJson, "opencode-go-chat"))
        assertNull(KimiQuota.resolve(providerJson, "account:zai-start-plan"))
        assertNull(KimiQuota.resolve(providerJson, null))
        assertNull(
            KimiQuota.resolve(
                """{"config":{"providerConfigRules":{"providerRules":[{"providerId":"kimi-code-intl","config":{"access":{"type":"api-key"}}}]}}}""",
                "kimi-code-intl",
            ),
            "no key → no call",
        )
    }

    // ── report: the injected-effects composition ──

    @Test
    fun reportComposesRuleFetchParseAndRender(): Unit = runBlocking {
        var fetchUrl: String? = null
        var fetchToken: String? = null
        val text = assertNotNull(
            KimiQuota.report(
                providerJson = { providerJson },
                providerId = "kimi-code-intl",
                fetch = { url, token ->
                    fetchUrl = url
                    fetchToken = token
                    endpointJson
                },
                nowMs = nowMs,
            ),
        )
        assertTrue("⏱ 5 hours: 68.26% libre" in text)
        assertEquals("https://api.kimi.ai/coding/v1/usages", fetchUrl)
        assertEquals("sk-kimi-fake-key", fetchToken, "the key rides the fetch's argument only")
    }

    @Test
    fun reportWithoutAKeyOrProviderNeverTouchesTheNetwork(): Unit = runBlocking {
        var fetched = false
        val fetch: suspend (String, String) -> String = { _, _ ->
            fetched = true
            ""
        }
        assertNull(KimiQuota.report(providerJson = { null }, providerId = "kimi-code-intl", fetch = fetch))
        assertNull(KimiQuota.report(providerJson = { providerJson }, providerId = null, fetch = fetch))
        assertNull(
            KimiQuota.report(providerJson = { providerJson }, providerId = "account:zai-start-plan", fetch = fetch),
            "a foreign provider never reaches the endpoint",
        )
        assertFalse(fetched)
    }

    @Test
    fun reportTurnsEveryFailureIntoAnHonestNull(): Unit = runBlocking {
        assertNull(
            KimiQuota.report(
                providerJson = { providerJson },
                providerId = "kimi-code-intl",
                fetch = { _, _ -> throw IOException("dead") },
            ),
        )
        assertNull(
            KimiQuota.report(
                providerJson = { providerJson },
                providerId = "kimi-code-intl",
                fetch = { _, _ -> "<html>cloudflare</html>" },
            ),
        )
    }

    @Test
    fun reportRethrowsCancellationInsteadOfFakingAFailure(): Unit = runBlocking {
        assertFailsWith<CancellationException> {
            KimiQuota.report(
                providerJson = { providerJson },
                providerId = "kimi-code-intl",
                fetch = { _, _ -> throw CancellationException("the job was cancelled") },
            )
        }
    }

    // ── the /quota ladder: the provider's own meter, then honest words ──

    private class LadderOps : ChannelOps {
        val asked = mutableListOf<ChannelQuery>()
        var answers: Map<String, String> = emptyMap()

        override suspend fun query(query: ChannelQuery): QueryAnswer {
            asked.add(query)
            return answers[queryKind(query)]?.let { QueryAnswer.Ok(it) }
                ?: QueryAnswer.Failed("internal", "no canned answer")
        }

        override suspend fun sendInbound(
            text: String,
            messageId: String,
            receivedAt: Long,
            attachments: List<InboundAttachment>,
        ) = InboundReceipt.UNAVAILABLE

        override suspend fun sendInboundAwait(
            text: String,
            messageId: String,
            receivedAt: Long,
            bindTaskId: String?,
        ) = InboundAnswer.Unavailable

        override suspend fun enqueueInbound(text: String, messageId: String, receivedAt: Long) = -1

        override suspend fun subscribe(taskId: String, workspacePath: String) {}
    }

    /** A bound conversation consuming the Kimi provider. */
    private fun kimiOps(quotaJson: String) = LadderOps().apply {
        answers = mapOf(
            "botStatus" to
                """{"bot":{"id":"daemon-local","enabled":true},"context":{"workspacePath":"/ws","activeTaskId":"task-77","mode":"yolo"}}""",
            "modelSelection" to
                """{"selection":{"providerId":"kimi-code-intl","modelId":"k3.1-pro"},"plans":[]}""",
            "quota" to quotaJson,
        )
    }

    private fun commands(o: LadderOps, direct: (suspend (String?) -> String?)?) = BotCommands(
        ops = o,
        hub = LiveHub(),
        daemonReset = { "" },
        quotaDirect = direct,
    )

    @Test
    fun theKimiRungGetsTheConversationsProviderAndItsCardWins(): Unit = runBlocking {
        val o = kimiOps("""{"generatedAt":1,"unavailableReason":"not_configured"}""")
        var seenProvider: String? = "<never>"
        val bc = commands(o) { provider ->
            seenProvider = provider
            "📊 <b>Kimi Code</b>\n⏱ 5 hours: 68.26% libre"
        }
        val reply = assertNotNull(bc.handle("/quota", 1L)).text
        assertEquals("kimi-code-intl", seenProvider, "the rung must be told WHICH provider the conversation consumes")
        assertTrue("68.26%" in reply, reply)
    }

    @Test
    fun anUnreadableKimiMeterBlamesTheKeyNotTheFork(): Unit = runBlocking {
        val o = kimiOps("""{"generatedAt":1,"unavailableReason":"not_configured"}""")
        val reply = assertNotNull(commands(o) { _ -> null }.handle("/quota", 1L)).text
        assertEquals(BotCommands.QUOTA_KIMI_UNREADABLE, reply)
        assertFalse("not_configured" in reply, "the fork's not_configured would blame the wrong thing")
    }
}
