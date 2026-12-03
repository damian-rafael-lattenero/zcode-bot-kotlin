package dev.lattenero.bot.channel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CarbonText — the born-image card's laws: a well-formed mono string, box
 * tables that align, emoji gone (Hack cannot paint them), no line wrapped
 * and nothing dropped.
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
    fun `the digest is a labeled card with a rule, a table and a code rail`(): Unit {
        val card = CarbonText.digest(voice(), "the channel speaks in images")
        println(card.text)
        assertTrue(card.text.startsWith("◆ DIGEST · the channel speaks in images"), card.text)
        assertTrue("▸ Step 1 · after Bash" in card.text, "the step names the tool it followed")
        assertTrue("▸ Step 2 · after Edit" in card.text)
        assertTrue("● Answer" in card.text, "the trailing step is the answer")
        assertTrue("─".repeat(CarbonText.RULE) in card.text, "the header rule frames the card")
        assertNull(card.language, "a mixed card rides the neutral grammar")
    }

    @Test
    fun `a markdown pipe table becomes an aligned box with numbers to the right`(): Unit {
        val card = CarbonText.digest(voice(), null)
        val table = listOf(
            "┌──────┬──────┬────────┐",
            "│ Step │ Tool │ Status │",
            "├──────┼──────┼────────┤",
            "│    1 │ Bash │ done   │",
            "│    2 │ Edit │ done   │",
            "└──────┴──────┴────────┘",
        ).joinToString("\n")
        assertTrue(table in card.text, "the box table is the card's:\n${card.text}")
    }

    @Test
    fun `a nu box table is re-boxed with the same columns and no leaked border`(): Unit {
        val card = CarbonText.message(
            "<pre>╭──────┬────────╮\n" +
                "│ Step │ Status │\n" +
                "├──────┼────────┤\n" +
                "│    1 │ done   │\n" +
                "╰──────┴────────╯</pre>",
        )
        assertNotNull(card)
        assertTrue("┌──────┬────────┐" in card.text, card.text)
        assertTrue("│    1 │ done   │" in card.text, "the number column keeps its ones place:\n${card.text}")
        assertFalse("╭" in card.text, "the nu borders never reach the card:\n${card.text}")
    }

    @Test
    fun `a rich html table becomes the same box`(): Unit {
        val card = CarbonText.message(
            "<table bordered><tr><th>Step</th><th>Tool</th></tr>" +
                "<tr><td>1</td><td>Bash</td></tr></table>",
        )
        assertNotNull(card)
        assertTrue(
            "│ Step │ Tool │\n├──────┼──────┤\n│    1 │ Bash │" in card.text,
            "the native table is painted as a box:\n${card.text}",
        )
    }

    @Test
    fun `classic html loses its tags and keeps its words`(): Unit {
        val card = CarbonText.message("✅ <b>«Build»</b> — done in 42s\nRun: <code>nu test.nu</code>")
        assertNotNull(card)
        assertEquals("«Build» — done in 42s\nRun: nu test.nu", card.text)
    }

    @Test
    fun `a message that is one pre keeps its language and paints as pure code`(): Unit {
        val card = CarbonText.message("<pre><code class=\"language-kotlin\">fun main() = 1\n</code></pre>")
        assertNotNull(card)
        assertEquals("fun main() = 1", card.text, "pure code earns no rail: the whole card IS the code")
        assertEquals("kotlin", card.language, "the highlighter gets the real slug")
    }

    @Test
    fun `a code block inside a mixed card earns a labeled rail`(): Unit {
        val card = CarbonText.message("Run this:\n<pre><code class=\"language-nu\">ls | first 3\n</code></pre>\nThen read it.")
        assertNotNull(card)
        assertTrue("── nu " in card.text, "the fence names its language:\n${card.text}")
        assertTrue(card.text.lines().any { it.startsWith("─") && it.length >= CarbonText.RULE }, card.text)
        assertEquals(card.language, null)
    }

    @Test
    fun `emoji never reach the canvas and the geometric glyphs stay`(): Unit {
        val card = CarbonText.message("🧾 Digest ✅ done 🟢 live ▶ go")
        assertNotNull(card)
        val text = card.text
        listOf("🧾", "✅", "🟢").forEach { emoji ->
            assertFalse(emoji in text, "emoji '$emoji' must not reach silicon:\n$text")
        }
        assertTrue("Digest" in text && "done" in text && "live" in text, text)
        assertTrue("▶" in text, "a geometric glyph Hack really has is not an emoji:\n$text")
    }

    @Test
    fun `a long line is kept whole - the image grows, the text never wraps`(): Unit {
        val long = "x".repeat(250)
        val card = CarbonText.message("<pre>$long</pre>")
        assertNotNull(card)
        assertEquals(long, card.text, "no up-front wrap: the edge's last resort owns that")
    }

    @Test
    fun `entities return to their characters`(): Unit {
        val card = CarbonText.message("a &lt; b &amp;&amp; c &gt; d")
        assertNotNull(card)
        assertEquals("a < b && c > d", card.text)
    }

    @Test
    fun `br is a line break in a rich body`(): Unit {
        val card = CarbonText.message("one<br>two<br/>three")
        assertNotNull(card)
        assertEquals("one\ntwo\nthree", card.text)
    }

    @Test
    fun `a message with no content answers null`(): Unit {
        assertNull(CarbonText.message(""))
        assertNull(CarbonText.message("<b></b>\n \n"))
    }

    @Test
    fun `headings and bullets are shaped, inline markers fall`(): Unit {
        val card = CarbonText.message("<b>Plan</b>\n## Next steps\n- **run** the `suite`\n- ship it")
        assertNotNull(card)
        assertEquals("Plan\n■ Next steps\n• run the suite\n• ship it", card.text)
    }

    @Test
    fun `the title is one line and the box table pads short rows`(): Unit {
        val card = CarbonText.digest(
            TurnVoice(listOf(TurnProse("| a | b | c |\n|---|---|---|\n| 1 |"))),
            "two\nlines",
        )
        assertTrue("◆ DIGEST · two lines" in card.text, card.text)
        assertTrue("│ 1 │   │   │" in card.text, "a short row is padded, never refused:\n${card.text}")
    }
}
