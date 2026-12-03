package dev.lattenero.bot.channel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CarbonText — the document's laws and the plain fallback: the digest's
 * labeled steps, box tables, framed code, the message's title extraction,
 * and nothing ever wrapped or dropped.
 */
class CarbonTextTest {

    private fun voice(): TurnVoice = TurnVoice(
        listOf(
            TurnProse(
                "I mapped the send surfaces.\n\n" +
                    "| Step | Tool | Status |\n" +
                    "|---|---|---|\n" +
                    "| 1 | Bash | done |\n" +
                    "| 2 | Edit | done |",
                afterTool = "Bash",
            ),
            TurnProse("```kotlin\nfun seal(): String = \"done\"\n```", afterTool = "Edit"),
            TurnProse("The mirror now paints its digest."),
        ),
    )

    @Test
    fun `the digest is a typed document - headings, prose, a table, code, the answer`(): Unit {
        val doc = CarbonText.digest(voice(), "the channel speaks in images")
        assertEquals("Digest", doc.title)
        assertEquals("◆", doc.symbol)
        assertEquals("the channel speaks in images", doc.subtitle)
        val headings = doc.blocks.filterIsInstance<CardBlock.Heading>()
        assertEquals(listOf("Step 1 · after Bash", "Step 2 · after Edit", "Answer"), headings.map { it.text })
        assertEquals(CardHeading.ANSWER, headings.last().kind)
        val table = doc.blocks.filterIsInstance<CardBlock.Table>().single()
        assertEquals(listOf("Step", "Tool", "Status"), table.rows.first())
        val code = doc.blocks.filterIsInstance<CardBlock.Code>().single()
        assertEquals("kotlin", code.language)
        assertTrue("fun seal()" in code.text)
    }

    @Test
    fun `the plain fallback is the well-formed mono card`(): Unit {
        val text = CarbonText.plain(CarbonText.digest(voice(), "the channel speaks in images"))
        assertTrue(text.startsWith("◆ Digest · the channel speaks in images"), text)
        assertTrue("▸ Step 1 · after Bash" in text, text)
        assertTrue("● Answer" in text, text)
        assertTrue(
            "┌──────┬──────┬────────┐\n│ Step │ Tool │ Status │\n├──────┼──────┼────────┤\n" +
                "│    1 │ Bash │ done   │\n│    2 │ Edit │ done   │\n└──────┴──────┴────────┘" in text,
            "the pipe table is a box:\n$text",
        )
        assertTrue("── kotlin " in text, "the fence earns its rail:\n$text")
        assertTrue("─".repeat(CarbonText.RULE) in text, text)
    }

    @Test
    fun `a message's first short line is the card's title`(): Unit {
        val doc = CarbonText.message("✅ <b>«Build»</b> — done in 42s\nRun: <code>nu test.nu</code>")
        assertNotNull(doc)
        assertEquals("✅ «Build» — done in 42s", doc.title)
        assertEquals(1, doc.blocks.size)
        assertTrue(doc.blocks.single() is CardBlock.Prose)
    }

    @Test
    fun `a one-line message is all title and no body`(): Unit {
        val doc = CarbonText.message("🎁 Gifts refreshed")
        assertNotNull(doc)
        assertEquals("🎁 Gifts refreshed", doc.title)
        assertTrue(doc.blocks.isEmpty())
    }

    @Test
    fun `a pure code message keeps its language and no fake title`(): Unit {
        val doc = CarbonText.message("<pre><code class=\"language-kotlin\">fun main() = 1\n</code></pre>")
        assertNotNull(doc)
        assertNull(doc.title)
        assertEquals("KOTLIN", doc.badge)
        assertEquals("kotlin", CarbonText.languageOf(doc))
        assertEquals(CardBlock.Code("fun main() = 1", "kotlin"), doc.blocks.single())
    }

    @Test
    fun `a rich html table becomes a table block`(): Unit {
        val doc = CarbonText.message(
            "<table bordered><tr><th>Step</th><th>Tool</th></tr><tr><td>1</td><td>Bash</td></tr></table>",
        )
        assertNotNull(doc)
        val table = doc.blocks.filterIsInstance<CardBlock.Table>().single()
        assertEquals(listOf("Step", "Tool"), table.rows.first())
        assertEquals(listOf("1", "Bash"), table.rows[1])
    }

    @Test
    fun `a nu box table inside a pre is a table, never broken art`(): Unit {
        val doc = CarbonText.message(
            "<pre>╭──────┬────────╮\n│ Step │ Status │\n├──────┼────────┤\n│    1 │ done   │\n╰──────┴────────╯</pre>",
        )
        assertNotNull(doc)
        assertEquals(CardBlock.Table(listOf(listOf("Step", "Status"), listOf("1", "done"))), doc.blocks.single())
    }

    @Test
    fun `the bot's diff hunk becomes colored diff code`(): Unit {
        val doc = CarbonText.message(
            "📄 «turn»\n<pre>+ 5│ val new = 1\n− 4│ val old = 1\n+ 6│ done()\n+ 7│ end()\n</pre>",
        )
        assertNotNull(doc)
        val code = doc.blocks.filterIsInstance<CardBlock.Code>().single()
        assertEquals("diff", code.language)
        assertEquals("diff", CarbonText.languageOf(doc))
    }

    @Test
    fun `plain keeps a long line whole - the edge owns the last resort`(): Unit {
        val long = "x".repeat(250)
        val doc = CarbonDoc(title = null, blocks = listOf(CardBlock.Code(long, null)))
        assertTrue(CarbonText.plain(doc).contains(long), "no up-front wrap")
    }

    @Test
    fun `plain strips emoji - the mono glyphs stay`(): Unit {
        val doc = CarbonDoc(title = "🧾 Digest", symbol = "◆", blocks = listOf(CardBlock.Prose("✅ done 🟢 live")))
        val text = CarbonText.plain(doc)
        assertFalse("🧾" in text, text)
        assertFalse("✅" in text, text)
        assertTrue("◆ Digest" in text, text)
        assertTrue("done" in text && "live" in text, text)
    }

    @Test
    fun `a message with no content answers null`(): Unit {
        assertNull(CarbonText.message(""))
        assertNull(CarbonText.message("<b></b>\n \n"))
    }

    @Test
    fun `plain headings keep their glyph vocabulary`(): Unit {
        val doc = CarbonDoc(
            title = "T",
            blocks = listOf(
                CardBlock.Heading("Step 1", CardHeading.STEP),
                CardBlock.Heading("Answer", CardHeading.ANSWER),
                CardBlock.Heading("Notes", CardHeading.SECTION),
            ),
        )
        val text = CarbonText.plain(doc)
        assertTrue("▸ Step 1" in text && "● Answer" in text && "■ Notes" in text, text)
    }
}
