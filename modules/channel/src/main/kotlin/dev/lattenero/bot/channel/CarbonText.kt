package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText

/** A heading's own glyph vocabulary — the card's three ranks. */
enum class CardHeading { STEP, ANSWER, SECTION }

/**
 * One block of a card, TYPED: the document is the truth both renderers
 * paint — the designed HTML card ([CarbonHtml]) and the plain monospace
 * fallback ([CarbonText.plain], silicon's canvas).
 */
sealed interface CardBlock {
    /** A step, the answer, or a section head. */
    data class Heading(val text: String, val kind: CardHeading = CardHeading.STEP) : CardBlock

    /** The voice's words — markdown lines (bullets, emphasis, inline code). */
    data class Prose(val text: String) : CardBlock

    /** A fenced body; [language] is the fence's slug (null = plain text). */
    data class Code(val text: String, val language: String?) : CardBlock

    /** The first row is the header. */
    data class Table(val rows: List<List<String>>) : CardBlock
}

/**
 * THE CARD's document (the owner, 3/12: «like markdown with titles
 * subtitles, colours, highlights» [translated]): a title line, an optional
 * subtitle and badge, and the typed blocks in order. Pure data — the HTML
 * and the plain text are two renderings of THIS value.
 */
data class CarbonDoc(
    val title: String?,
    val symbol: String? = null,
    val subtitle: String? = null,
    val badge: String? = null,
    val blocks: List<CardBlock> = emptyList(),
)

/** One card on its way to Telegram: the document plus silicon's language hint. */
data class CarbonCard(val doc: CarbonDoc, val language: String? = null)

/**
 * THE CARBON CARD's content (the owner, 3/12). Two renderings share this
 * parse:
 * - [CarbonHtml] paints the designed card (title, subtitle, colored code,
 *   real tables, emoji) through headless Chrome;
 * - [plain] paints the monospace fallback for silicon (no Chrome, no node).
 *
 * The digest's structure: header (`◆ DIGEST · turn title`), each step
 * labeled with the tool it followed, the trailing step marked as the
 * answer; tables (nu boxes and markdown pipes) and fenced code become
 * their own blocks. The message's structure comes from the HTML the bot
 * already builds (classic or rich): prose, `<pre>` and `<table>`.
 */
// The card's whole surface: builders, the HTML walk, table/prose shaping and
// the plain renderer — one home (the project's TooManyFunctions pattern for
// render kernels).
@Suppress("TooManyFunctions")
object CarbonText {

    /** The digest's title. */
    const val DIGEST_TITLE: String = "Digest"

    /** The digest's mark — `◆` is a Hack glyph (the plain fallback). */
    const val DIGEST_SYMBOL: String = "◆"

    /** The plain fallback's section rule width. */
    const val RULE: Int = 64

    private const val RULE_MIN: Int = 48
    private const val CELL_PAD: Int = 1

    // ---- the builders -----------------------------------------------------

    /** The turn's digest as a document. */
    fun digest(voice: TurnVoice, title: String?): CarbonDoc {
        val total = voice.segments.size
        val blocks = voice.segments.flatMapIndexed { index, segment ->
            val label = labelOf(index, total, segment.afterTool)
            listOfNotNull(
                label?.let { CardBlock.Heading(it, if (index == total - 1) CardHeading.ANSWER else CardHeading.STEP) },
            ) + blocksOf(segment.text)
        }
        return CarbonDoc(
            title = DIGEST_TITLE,
            symbol = DIGEST_SYMBOL,
            subtitle = title?.let(::oneLine)?.takeIf { it.isNotEmpty() },
            blocks = blocks,
        )
    }

    /**
     * A born message's document: the HTML walked into blocks; the first
     * short prose line becomes the card's TITLE (a card opens with its
     * name), the rest is the body. Null when nothing survives.
     */
    fun message(html: String): CarbonDoc? {
        val items = walk(html).filterNot { it is Item.Prose && it.text.isBlank() }
        if (items.isEmpty()) return null
        val blocks = items.map(::blockOf)
        val (title, rest) = splitTitle(blocks)
        // no title = the whole message is the body; a title consumed its line
        val body = (if (title == null) blocks else rest).let(::dropEmptyProse)
        return CarbonDoc(
            title = title,
            badge = badgeOf(body),
            blocks = body,
        )
    }

    /** The plain monospace card — silicon's fallback, the whole document as one string. */
    fun plain(doc: CarbonDoc): String {
        val head = doc.title?.takeIf { it.isNotBlank() }?.let { title ->
            val first = listOfNotNull(doc.symbol, oneLine(title)).joinToString(" ")
            listOfNotNull(first, doc.subtitle?.let(::oneLine)?.takeIf { it.isNotEmpty() }).joinToString(" · ")
        }
        val body = doc.blocks.mapNotNull(::plainBlock).filter { it.isNotBlank() }.joinToString("\n\n")
        val text = if (head != null) {
            "$head\n${"─".repeat(ruleFor(head))}\n\n$body"
        } else {
            body
        }
        return normalize(text)
    }

    /** The language silicon paints a whole-card body with (only a code-only card earns one). */
    fun languageOf(doc: CarbonDoc): String? {
        val body = doc.blocks.filterNot { it is CardBlock.Heading }
        val only = body.singleOrNull() as? CardBlock.Code ?: return null
        return only.language
    }

    // ---- the digest labels -------------------------------------------------

    private fun labelOf(index: Int, total: Int, afterTool: String?): String? = when {
        total == 1 -> null
        index == total - 1 -> "Answer"
        afterTool != null -> "Step ${index + 1} · after ${oneLine(afterTool)}"
        else -> "Step ${index + 1}"
    }

    // ---- text → blocks (the digest's voice) --------------------------------

    /** A chunk of the voice: fences become Code, pipe tables become Table, prose stays Prose. */
    private fun blocksOf(text: String): List<CardBlock> =
        RichVoice.splitFences(text).flatMap { (isCode, language, chunk) ->
            if (isCode) {
                listOfNotNull(CardBlock.Code(chunk.trim('\n'), language).takeIf { it.text.isNotBlank() })
            } else {
                proseBlocks(chunk)
            }
        }

    /** Prose runs and markdown pipe tables, in order. */
    private fun proseBlocks(text: String): List<CardBlock> =
        markdownTables(PyText.splitLines(text)).filter { it.isNotBlank() }.map { chunk ->
            val table = tableOfChunk(chunk)
            table ?: proseBlock(chunk)
        }

    /** A prose chunk that IS a diff body becomes colored code (the /diff card). */
    private fun proseBlock(text: String): CardBlock =
        if (looksLikeDiff(text)) CardBlock.Code(text.trim('\n'), DIFF) else CardBlock.Prose(text.trim('\n'))

    private fun tableOfChunk(chunk: String): CardBlock.Table? {
        val lines = PyText.splitLines(chunk)
        if (!isMarkdownTable(lines)) return null
        val rows = markdownRows(lines)
        return rows.takeIf { it.size >= 2 }?.let(CardBlock::Table)
    }

    /** Splits a text at its markdown tables: each table becomes its own chunk (borders kept). */
    private fun markdownTables(lines: List<String>): List<String> = when {
        lines.isEmpty() -> emptyList()
        isMarkdownTable(lines) -> {
            val end = endOf(lines, ::isPipeRow)
            listOf(lines.take(end).joinToString("\n")) + markdownTables(lines.drop(end))
        }
        else -> {
            // the first line where a table STARTS (a header row followed by its rule)
            val tableAt = lines.indices.firstOrNull { at -> isMarkdownTable(lines.drop(at)) }
            if (tableAt == null) {
                listOf(lines.joinToString("\n"))
            } else {
                listOf(lines.take(tableAt).joinToString("\n")) + markdownTables(lines.drop(tableAt))
            }
        }
    }

    /**
     * THE DIFF SHAPE: the bot's own `+ 5│ code` / `− 4│ code` hunks — at
     * least four non-blank lines, every one carrying a diff marker.
     */
    private fun looksLikeDiff(text: String): Boolean {
        val lines = PyText.splitLines(text).filter { it.isNotBlank() }
        if (lines.size < MIN_DIFF_LINES) return false
        val marked = lines.count { line ->
            line.startsWith("+ ") || line.startsWith("- ") || line.startsWith("− ") || line.startsWith("@@")
        }
        return marked * WHOLE >= lines.size * DIFF_SHARE
    }

    // ---- HTML → blocks ----------------------------------------------------

    private sealed interface Item {
        data class Prose(val text: String) : Item
        data class Code(val body: String, val language: String?) : Item
        data class Table(val rows: List<List<String>>) : Item
    }

    private data class Walk(val at: Int, val items: List<Item>)

    private fun walk(html: String): List<Item> {
        val matches = BLOCK.findAll(html).toList()
        val walked = matches.fold(Walk(0, emptyList())) { acc, match ->
            Walk(
                at = match.range.last + 1,
                items = acc.items + Item.Prose(proseOf(html.substring(acc.at, match.range.first))) + blockOfHtml(match),
            )
        }
        return walked.items + Item.Prose(proseOf(html.substring(walked.at)))
    }

    private fun blockOfHtml(match: MatchResult): Item {
        val body = match.groupValues[2]
        return if (match.groupValues[1].equals("pre", ignoreCase = true)) preOf(body) else tableOf(body)
    }

    private fun preOf(body: String): Item {
        val fenced = CODE_CLASS.find(body)
        val language = fenced?.groupValues?.get(1)?.let(::oneLine)?.takeIf { it.isNotEmpty() }
        val code = unescape(tagsOff(fenced?.groupValues?.get(2) ?: body))
        // A PRE THAT IS A NU BOX TABLE is a table, not code.
        val table = code.takeIf { language == null }
            ?.let(NuTable::parse)
            ?.filterIsInstance<NuTable.Segment.Table>()
            ?.firstOrNull()
        if (table != null) return Item.Table(table.rows)
        val detected = language ?: DIFF.takeIf { looksLikeDiff(code) }
        return Item.Code(code, detected)
    }

    private fun tableOf(body: String): Item = Item.Table(
        TR.findAll(body).map { row ->
            CELL.findAll(row.groupValues[1]).map { cell ->
                oneLine(unescape(tagsOff(cell.groupValues[1])))
            }.toList()
        }.toList(),
    )

    private fun proseOf(html: String): String = unescape(tagsOff(BR.replace(html, "\n")))

    private fun tagsOff(html: String): String = TAGS.replace(html, "")

    private fun unescape(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")

    /** The item's block form: a diff-shaped prose becomes Code[diff], a plain table stays a table. */
    private fun blockOf(item: Item): CardBlock = when (item) {
        is Item.Prose -> proseBlock(item.text)
        is Item.Code -> CardBlock.Code(item.body.trim('\n'), item.language)
        is Item.Table -> CardBlock.Table(item.rows)
    }

    /**
     * THE CARD OPENS WITH ITS NAME: the first short prose line becomes the
     * title when something else follows (a one-line message IS the title,
     * with no body). A long first line stays prose — a title is a name,
     * not a paragraph.
     */
    private fun splitTitle(blocks: List<CardBlock>): Pair<String?, List<CardBlock>> {
        val first = blocks.firstOrNull() as? CardBlock.Prose
        val lines = first?.text?.let(PyText::splitLines).orEmpty()
        val head = lines.firstOrNull { it.isNotBlank() }?.trim()
        if (first == null || head == null) return null to blocks
        val restOfFirst = lines.dropWhile { it != head }.drop(1).joinToString("\n").trim()
        val rest = listOfNotNull(restOfFirst.takeIf { it.isNotBlank() }?.let(CardBlock::Prose)) + blocks.drop(1)
        // a name needs something to name — or the message IS that single line
        val onlyLine = blocks.size == 1 && lines.count { it.isNotBlank() } == 1
        val names = rest.isNotEmpty() || onlyLine
        return if (names && PyText.cpLength(head) <= TITLE_CAP) head to rest else null to blocks
    }

    private fun dropEmptyProse(blocks: List<CardBlock>): List<CardBlock> =
        blocks.filterNot { it is CardBlock.Prose && it.text.isBlank() }

    private fun badgeOf(blocks: List<CardBlock>): String? {
        val body = blocks.filterNot { it is CardBlock.Heading }
        val only = body.singleOrNull() as? CardBlock.Code ?: return null
        return only.language?.uppercase() ?: "CODE"
    }

    // ---- the plain rendering ---------------------------------------------

    private fun plainBlock(block: CardBlock): String? = when (block) {
        is CardBlock.Heading -> {
            val glyph = when (block.kind) {
                CardHeading.STEP -> "▸"
                CardHeading.ANSWER -> "●"
                CardHeading.SECTION -> "■"
            }
            "$glyph ${oneLine(block.text)}"
        }
        is CardBlock.Prose -> shapeProse(block.text)
        is CardBlock.Code -> codeSection(block.language, block.text)
        is CardBlock.Table -> boxTable(block.rows)
    }

    /** The shaped prose of a chunk: blank runs collapse, tables become boxes. */
    internal fun shapeProse(text: String): String =
        collapseBlank(shapeLines(PyText.splitLines(text).map { it.trimEnd() })).joinToString("\n").trim('\n')

    private fun shapeLines(lines: List<String>): List<String> = when {
        lines.isEmpty() -> emptyList()
        isMarkdownTable(lines) -> {
            val end = endOf(lines, ::isPipeRow)
            listOf(boxTable(markdownRows(lines.take(end)))) + shapeLines(lines.drop(end))
        }
        isBoxLine(lines.first()) -> {
            val end = endOf(lines, ::isBoxLine)
            val run = lines.take(end)
            val table = NuTable.parse(run.joinToString("\n"))
                ?.filterIsInstance<NuTable.Segment.Table>()
                ?.firstOrNull()
            val rendered = table?.let { boxTable(it.rows) }?.let(::listOf) ?: run.map(::shapeLine)
            rendered + shapeLines(lines.drop(end))
        }
        else -> listOf(shapeLine(lines.first())) + shapeLines(lines.drop(1))
    }

    private fun endOf(lines: List<String>, matches: (String) -> Boolean): Int =
        lines.indexOfFirst { !matches(it) }.let { if (it < 0) lines.size else it }

    @Suppress("ReturnCount") // three honest shapes: blank, pre-shaped (indented), prose
    private fun shapeLine(line: String): String {
        if (line.isBlank()) return ""
        // indented lines are already shaped output (aligned art, lists): verbatim
        if (line.startsWith("    ") || line.startsWith("\t")) return stripEmoji(line).trimEnd()
        val trimmed = line.trimStart()
        val indent = line.take(line.length - trimmed.length)
        val shaped = when {
            HEADING.matches(trimmed) -> "■ " + trimmed.dropWhile { it == '#' || it == ' ' }
            BULLET.matches(trimmed) -> "• " + trimmed.drop(1).trimStart()
            else -> trimmed
        }
        return indent + shapeInline(shaped)
    }

    private fun shapeCell(cell: String): String = shapeInline(oneLine(cell))

    /** The inline markers a canvas cannot draw: emphasis, ticks, links. */
    private fun shapeInline(text: String): String {
        val links = LINK.replace(text) { match -> "${match.groupValues[1]} (${match.groupValues[2]})" }
        val bold = BOLD.replace(links, "$1")
        return stripEmoji(TICK.replace(bold, "$1")).trim()
    }

    /**
     * THE ONE BOX TABLE: header first, thin borders, every column as wide as
     * its widest cell, numeric columns right-aligned (numbers read down the
     * ones place). A row with fewer cells is padded, never refused.
     */
    @Suppress("ReturnCount") // each guard names an empty shape: no rows, no columns
    internal fun boxTable(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        val columns = rows.maxOf { it.size }
        if (columns == 0) return ""
        val grid = rows.map { row -> List(columns) { at -> shapeCell(row.getOrElse(at) { "" }) } }
        val widths = List(columns) { at -> grid.maxOf { it[at].let(PyText::cpLength) }.coerceAtLeast(1) }
        val numeric = List(columns) { at ->
            val body = grid.drop(1)
            body.isNotEmpty() && body.all { NUMERIC.matches(it[at]) }
        }
        val rule = { left: String, joint: String, right: String ->
            left + widths.joinToString(joint) { width -> "─".repeat(width + CELL_PAD * 2) } + right
        }
        val lines = buildList {
            add(rule(TOP_LEFT, TOP_JOINT, TOP_RIGHT))
            grid.forEachIndexed { index, row ->
                add(
                    "│" + row.mapIndexed { at, cell ->
                        " ".repeat(CELL_PAD) + pad(cell, widths[at], numeric[at]) + " ".repeat(CELL_PAD)
                    }.joinToString("│") + "│",
                )
                if (index == 0) add(rule(MID_LEFT, MID_JOINT, MID_RIGHT))
            }
            add(rule(BOTTOM_LEFT, BOTTOM_JOINT, BOTTOM_RIGHT))
        }
        return lines.joinToString("\n")
    }

    /** Every emoji the fleet's texts carry, gone before a silicon canvas. */
    internal fun stripEmoji(text: String): String {
        val out = StringBuilder(text.length)
        text.codePoints().forEach { cp -> if (!isEmoji(cp)) out.appendCodePoint(cp) }
        return out.toString()
    }

    // ---- the small laws ---------------------------------------------------

    private fun isMarkdownTable(lines: List<String>): Boolean =
        lines.size >= 2 && isPipeRow(lines[0]) && isPipeSeparator(lines[1])

    private fun isPipeRow(line: String): Boolean = line.count { it == PIPE } >= 2

    private fun isPipeSeparator(line: String): Boolean =
        line.count { it == '-' } >= 1 && line.any { it == PIPE } && line.all { it in PIPE_RULE_CHARS }

    private fun markdownRows(lines: List<String>): List<List<String>> =
        listOf(pipeCells(lines.first())) + lines.drop(2).filter(::isPipeRow).map(::pipeCells)

    private fun pipeCells(line: String): List<String> =
        line.trim().removePrefix(PIPE.toString()).removeSuffix(PIPE.toString())
            .split(PIPE)
            .map { shapeCell(it.trim()) }

    private fun isBoxLine(line: String): Boolean = line.trimStart().firstOrNull() in BOX_GLYPHS

    private fun codeSection(language: String?, code: String): String {
        val body = code.trim('\n')
        if (body.isBlank()) return ""
        val label = language?.let(::oneLine)?.takeIf { it.isNotEmpty() } ?: "code"
        val head = "── $label "
        val widest = PyText.splitLines(body).maxOfOrNull(PyText::cpLength) ?: 0
        val width = (widest + 2).coerceIn(RULE, RULE_WIDE)
            .coerceAtLeast(PyText.cpLength(head) + RULE_TAIL)
        val rail = head + "─".repeat((width - PyText.cpLength(head)).coerceAtLeast(RULE_TAIL))
        return "$rail\n$body\n${"─".repeat(width)}"
    }

    private fun ruleFor(heading: String): Int = PyText.cpLength(heading).coerceIn(RULE_MIN, RULE)

    private fun oneLine(text: String): String =
        stripEmoji(text).replace(WHITESPACE, " ").trim()

    private fun pad(cell: String, width: Int, numeric: Boolean): String {
        val missing = (width - PyText.cpLength(cell)).coerceAtLeast(0)
        return if (numeric) " ".repeat(missing) + cell else cell + " ".repeat(missing)
    }

    private fun collapseBlank(lines: List<String>): List<String> = lines.fold(emptyList()) { acc, line ->
        if (line.isBlank() && (acc.isEmpty() || acc.last().isBlank())) acc else acc + line
    }

    private fun normalize(text: String): String =
        collapseBlank(PyText.splitLines(text).map { it.trimEnd() }).joinToString("\n").trim('\n')

    /** Emoji and their joiners: no glyph, no place on a silicon canvas. */
    private fun isEmoji(cp: Int): Boolean =
        cp in EMOJI_SUPPLEMENTARY || cp in EMOJI_SYMBOLS || cp in EMOJI_STARS ||
            cp in EMOJI_TECH || cp == ZWJ || cp in VARIATION_SELECTORS

    private const val PIPE = '|'
    private const val ZWJ = 0x200D
    private const val RULE_WIDE = 100
    private const val RULE_TAIL = 4
    private const val WHOLE = 100
    private const val DIFF_SHARE = 70
    private const val MIN_DIFF_LINES = 4
    private const val TITLE_CAP = 100
    private const val DIFF = "diff"

    private val EMOJI_SUPPLEMENTARY = 0x1F000..0x1FAFF
    private val EMOJI_SYMBOLS = 0x2600..0x27BF
    private val EMOJI_STARS = 0x2B00..0x2BFF
    private val EMOJI_TECH = 0x2300..0x23FF
    private val VARIATION_SELECTORS = 0xFE00..0xFE0F

    private const val TOP_LEFT = "┌"
    private const val TOP_JOINT = "┬"
    private const val TOP_RIGHT = "┐"
    private const val MID_LEFT = "├"
    private const val MID_JOINT = "┼"
    private const val MID_RIGHT = "┤"
    private const val BOTTOM_LEFT = "└"
    private const val BOTTOM_JOINT = "┴"
    private const val BOTTOM_RIGHT = "┘"

    private const val PIPE_RULE_CHARS = "|-: \t"

    private val BOX_GLYPHS = setOf('│', '╭', '╰', '┌', '└', '┏', '┗', '├', '┣', '─')

    private val BLOCK = Regex("(?is)<(pre|table)\\b[^>]*>(.*?)</\\1\\s*>")
    private val CODE_CLASS =
        Regex("(?is)<code\\b[^>]*class\\s*=\\s*[\"']?language-([\\w+#-]+)[\"']?[^>]*>(.*?)</code\\s*>")
    private val TR = Regex("(?is)<tr\\b[^>]*>(.*?)</tr\\s*>")
    private val CELL = Regex("(?is)<t[hd]\\b[^>]*>(.*?)</t[hd]\\s*>")
    private val BR = Regex("(?i)<br\\s*/?>")
    private val TAGS = Regex("(?s)<[^>]*>")
    private val HEADING = Regex("^#{1,6}\\s+\\S.*$")
    private val BULLET = Regex("^[-*]\\s+\\S.*$")
    private val LINK = Regex("\\[([^]]+)]\\(([^)]+)\\)")
    private val BOLD = Regex("\\*\\*([^*\\n]+)\\*\\*")
    private val TICK = Regex("`([^`\\n]+)`")
    private val WHITESPACE = Regex("\\s+")
    private val NUMERIC = Regex("-?[0-9][0-9.,]*%?")
}
