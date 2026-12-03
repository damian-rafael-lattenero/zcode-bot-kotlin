package dev.lattenero.bot.channel

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * CarbonHtml — the designed card's laws: the head, the colored step dots,
 * real tables with numeric alignment, Shiki placeholders, painted diffs,
 * and markdown that can never inject markup.
 */
class CarbonHtmlTest {

    private fun doc(): CarbonDoc = CarbonDoc(
        title = "Digest",
        symbol = "◆",
        subtitle = "the channel speaks in images",
        badge = "KOTLIN",
        blocks = listOf(
            CardBlock.Heading("Step 1 · after Bash", CardHeading.STEP),
            CardBlock.Prose("I mapped the **choke point** and the `seal`:\n\n- first\n- second"),
            CardBlock.Table(
                listOf(
                    listOf("Step", "Tool", "Status"),
                    listOf("1", "Bash", "done"),
                ),
            ),
            CardBlock.Code("fun main() = 1", "kotlin"),
            CardBlock.Heading("Answer", CardHeading.ANSWER),
            CardBlock.Prose("Done. 🧾"),
        ),
    )

    @Test
    fun `the page carries the head, the badge and the footer`(): Unit {
        val html = CarbonHtml.of(doc())
        assertTrue(html.startsWith("<!doctype html>"), html.take(40))
        assertTrue("<div class=\"title\"><span class=\"glyph\">◆</span>Digest</div>" in html, "the glyph rides the title")
        assertTrue("<div class=\"sub\">the channel speaks in images</div>" in html)
        assertTrue("<div class=\"badge\">KOTLIN</div>" in html)
        assertTrue("zcode · mirror bot" in html, "the footer is the card's brand")
    }

    @Test
    fun `steps and the answer wear their own dots`(): Unit {
        val html = CarbonHtml.of(doc())
        assertTrue("<div class=\"step\"><span class=\"dot\"></span>Step 1 · after Bash</div>" in html, html)
        assertTrue("<div class=\"step answer\"><span class=\"dot\"></span>Answer</div>" in html)
    }

    @Test
    fun `markdown becomes html and never injects markup`(): Unit {
        val html = CarbonHtml.of(
            CarbonDoc(
                title = "T",
                blocks = listOf(CardBlock.Prose("**bold** and `code` and <script>x</script>\n\n- one\n- two")),
            ),
        )
        assertTrue("<strong>bold</strong>" in html)
        assertTrue("<code>code</code>" in html)
        assertTrue("<ul><li>one</li><li>two</li></ul>" in html, html)
        assertFalse("<script>" in html, "the prose is escaped, never executed")
        assertTrue("&lt;script&gt;" in html)
    }

    @Test
    fun `a table is real html with numeric columns to the right`(): Unit {
        val html = CarbonHtml.of(doc())
        assertTrue("<table><tr><th>Step</th><th>Tool</th><th>Status</th></tr>" in html, html)
        assertTrue("<tr><td class=\"num\">1</td><td>Bash</td><td>done</td></tr>" in html)
    }

    @Test
    fun `a code block rides the shiki placeholder`(): Unit {
        val html = CarbonHtml.of(doc())
        assertTrue("<pre class=\"carbon-src\" data-lang=\"kotlin\">fun main() = 1</pre>" in html, html)
        assertTrue("<span>kotlin</span><span>1 lines</span>" in html, "the head names the language and the size")
    }

    @Test
    fun `a diff is painted here - no highlighter needed`(): Unit {
        val html = CarbonHtml.of(
            CarbonDoc(
                title = "Diff",
                blocks = listOf(CardBlock.Code("+ 5│ new\n− 4│ old\n  ctx", "diff")),
            ),
        )
        assertTrue("<span class=\"dl add\">+ 5│ new</span>" in html, html)
        assertTrue("<span class=\"dl del\">− 4│ old</span>" in html)
        assertTrue("<span class=\"dl ctx\">  ctx</span>" in html)
    }

    @Test
    fun `a long code line is never wrapped in the html`(): Unit {
        val long = "x".repeat(300)
        val html = CarbonHtml.of(CarbonDoc(title = "T", blocks = listOf(CardBlock.Code(long, "text"))))
        assertTrue(long in html, "the card grows sideways; the edge wraps only at the ceiling")
    }
}
