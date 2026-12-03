package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText

/**
 * THE CARD'S PAGES (the owner, 3/12: the beautiful card still obeys
 * Telegram's ceilings): one document is one image while its ESTIMATED
 * height fits [BUDGET_PX]; past it the blocks split across pages, each page
 * carrying the same title and a `N/M` subtitle mark.
 *
 * The estimate is a layout budget, not a measurement: prose at ~80 cols a
 * line, code at 26 px a line, tables at 44 px a row — deliberately
 * conservative, so the real render stays under Telegram's 10 000-px sum
 * (the edge steps the device scale down if a page still overshoots).
 */
object CarbonPages {

    /** The CSS-pixel budget per page (at 2× this stays under the photo sum). */
    const val BUDGET_PX: Int = 3200

    /** The card chrome (header + footer + padding) every page pays. */
    private const val CHROME_PX: Int = 250

    /** A code block is cut into units of this many lines before packing. */
    private const val CODE_UNIT_LINES: Int = 40

    /** Prose wraps around this width in the designed card. */
    private const val PROSE_COLUMNS: Int = 80

    private const val HEADING_PX = 52
    private const val PROSE_LINE_PX = 34
    private const val PROSE_PAD_PX = 26
    private const val CODE_LINE_PX = 26
    private const val CODE_PAD_PX = 80
    private const val TABLE_ROW_PX = 44
    private const val TABLE_PAD_PX = 34

    private val PARAGRAPHS = Regex("\\n\\s*\\n")

    /** The document as one page, or as many — each keeping the doc's head. */
    fun of(doc: CarbonDoc): List<CarbonDoc> {
        val pages = pack(units(doc.blocks))
        if (pages.size <= 1) return listOf(doc)
        return pages.mapIndexed { index, blocks ->
            doc.copy(
                blocks = blocks,
                subtitle = listOfNotNull(doc.subtitle, "${index + 1}/${pages.size}").joinToString(" · "),
            )
        }
    }

    /** The blocks at page granularity: code cut by lines, prose by paragraphs. */
    private fun units(blocks: List<CardBlock>): List<CardBlock> = blocks.flatMap { block ->
        when (block) {
            is CardBlock.Code -> PyText.splitLines(block.text)
                .chunked(CODE_UNIT_LINES)
                .map { lines -> CardBlock.Code(lines.joinToString("\n"), block.language) }

            is CardBlock.Prose -> block.text.split(PARAGRAPHS)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map(CardBlock::Prose)

            is CardBlock.Heading, is CardBlock.Table -> listOf(block)
        }
    }

    /** The packing's running page: what is finished, what is open, its estimated height. */
    private data class Packing(val pages: List<List<CardBlock>>, val open: List<CardBlock>, val height: Int)

    private fun pack(units: List<CardBlock>): List<List<CardBlock>> {
        val packed = units.fold(Packing(emptyList(), emptyList(), CHROME_PX)) { acc, block ->
            val height = estimate(block)
            if (acc.open.isNotEmpty() && acc.height + height > BUDGET_PX) {
                Packing(acc.pages + listOf(acc.open), listOf(block), CHROME_PX + height)
            } else {
                Packing(acc.pages, acc.open + block, acc.height + height)
            }
        }
        val all = if (packed.open.isEmpty()) packed.pages else packed.pages + listOf(packed.open)
        return noOrphanHeading(all)
    }

    /** A heading at a page's tail moves down to name the next page's content. */
    private fun noOrphanHeading(pages: List<List<CardBlock>>): List<List<CardBlock>> =
        pages.fold(emptyList()) { acc, page ->
            val previous = acc.lastOrNull()
            if (previous != null && previous.size > 1 && previous.last() is CardBlock.Heading) {
                acc.dropLast(1) + listOf(previous.dropLast(1)) + listOf(listOf(previous.last()) + page)
            } else {
                acc + listOf(page)
            }
        }

    private fun estimate(block: CardBlock): Int = when (block) {
        is CardBlock.Heading -> HEADING_PX
        is CardBlock.Prose -> PyText.splitLines(block.text).sumOf { line ->
            (PyText.cpLength(line) / PROSE_COLUMNS) + 1
        } * PROSE_LINE_PX + PROSE_PAD_PX
        is CardBlock.Code -> (block.text.count { it == '\n' } + 1) * CODE_LINE_PX + CODE_PAD_PX
        is CardBlock.Table -> (block.rows.size + 1) * TABLE_ROW_PX + TABLE_PAD_PX
    }
}
