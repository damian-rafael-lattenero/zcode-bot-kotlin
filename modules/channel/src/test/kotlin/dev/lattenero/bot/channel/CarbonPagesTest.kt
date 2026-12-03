package dev.lattenero.bot.channel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * CarbonPages — the card still obeys the photo ceilings: a short document
 * is one page, a long one splits with the same head and a N/M mark, and a
 * heading never dangles at a page's tail.
 */
class CarbonPagesTest {

    private fun code(lines: Int): CardBlock =
        CardBlock.Code((1..lines).joinToString("\n") { "line $it" }, "kotlin")

    @Test
    fun `a short document is one page, byte for byte`(): Unit {
        val doc = CarbonDoc(title = "T", blocks = listOf(CardBlock.Prose("short")))
        assertEquals(listOf(doc), CarbonPages.of(doc))
    }

    @Test
    fun `a long body splits - every page keeps the title and marks its place`(): Unit {
        val doc = CarbonDoc(
            title = "Digest",
            subtitle = "the turn",
            blocks = listOf(code(400)),
        )
        val pages = CarbonPages.of(doc)
        assertTrue(pages.size > 1, "400 code lines never fit one photo")
        assertEquals("Digest", pages.first().title)
        assertTrue(pages.all { it.subtitle?.startsWith("the turn · ") == true }, "the turn rides every page")
        val firstSubtitle = assertNotNull(pages.first().subtitle)
        assertTrue(firstSubtitle.endsWith("1/${pages.size}"), firstSubtitle)
        val lastSubtitle = assertNotNull(pages.last().subtitle)
        assertTrue(lastSubtitle.endsWith("${pages.size}/${pages.size}"), lastSubtitle)
        val lines = pages.flatMap { page ->
            page.blocks.filterIsInstance<CardBlock.Code>().flatMap { it.text.lines() }
        }
        assertEquals(400, lines.size, "paging loses nothing")
        assertEquals("line 1", lines.first())
        assertEquals("line 400", lines.last())
    }

    @Test
    fun `a heading never dangles at a page's tail`(): Unit {
        val doc = CarbonDoc(
            title = "T",
            blocks = listOf(code(120), CardBlock.Heading("Answer", CardHeading.ANSWER), code(120)),
        )
        val pages = CarbonPages.of(doc)
        assertTrue(pages.size >= 2, "the body pages")
        assertTrue(pages.dropLast(1).none { it.blocks.lastOrNull() is CardBlock.Heading }, "a heading names content")
    }
}
