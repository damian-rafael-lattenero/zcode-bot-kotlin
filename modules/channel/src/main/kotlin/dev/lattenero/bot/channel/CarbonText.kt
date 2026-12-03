package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText

/**
 * One born-as-image card: the well-formed monospace [text] plus the
 * grammar that paints it. A null [language] is the neutral `log` grammar —
 * the right face for a mixed card (measured 3/12); a code-only message
 * carries its real slug so the highlighter paints it.
 */
data class CarbonCard(val text: String, val language: String? = null)

/**
 * THE CARBON CARD (the owner, 3/12: «every message … png carbon images, I
 * want to read them beautifully» [translated]): a born-as-image message is a
 * WELL-FORMED MONOSPACE STRING — headings, mono glyphs, aligned box tables,
 * fenced code framed as sections — and the edge paints it with silicon in
 * the owner's teal palette ([PngRender]). Pure: text in, text out; nothing
 * here touches silicon, disk or the network.
 *
 * The laws the card obeys:
 * - NO EMOJI ever reaches the canvas: Hack has no emoji glyphs and the
 *   Apple Color Emoji fallback panics silicon (measured 3/12), so emoji are
 *   dropped and the card's own markers are glyphs Hack really has
 *   (`◆ ▸ ● ● ■ •`). The words carry the meaning; the glyphs carry the shape.
 * - TABLES ARE BOXES: nu's `│ … │` tables and markdown pipe tables both
 *   become one thin-bordered, column-aligned box table. Alignment is the
 *   whole point — a table that wraps on a phone reads as noise.
 * - NO LINE IS WRAPPED and no line is dropped here: the image grows as wide
 *   as its longest line and the edge pages tall bodies (the 25/11 law).
 * - A PURE CODE MESSAGE keeps its real language for the highlighter; a
 *   mixed card rides the neutral `log` grammar (measured 3/12: the Kotlin
 *   grammar colours prose words at random; `log` leaves prose quiet and
 *   still colours numbers and strings).
 */
// The card's whole surface: digest, message, tables, shaping, the walk —
// one home (the project's own TooManyFunctions pattern for render kernels).
@Suppress("TooManyFunctions")
object CarbonText {

    /** The digest's first line. `◆` is a Hack glyph; emoji never reach the canvas. */
    const val DIGEST_HEAD: String = "◆ DIGEST"

    /** The section rule width: wide enough to frame, narrow enough to read. */
    const val RULE: Int = 64

    /** A rule never shrinks under this many cols (a tiny label still gets a rail). */
    private const val RULE_MIN: Int = 48

    /** One space on each side of a box-table cell. */
    private const val CELL_PAD: Int = 1

    /**
     * THE TURN'S DIGEST as one card: the header (`◆ DIGEST · title`), a rule,
     * then every step labeled with the tool it followed and the trailing step
     * marked as the answer — the same structure [TurnDigest] speaks, shaped
     * for a canvas instead of a chat bubble.
     */
    fun digest(voice: TurnVoice, title: String?): CarbonCard {
        val heading = listOfNotNull(
            DIGEST_HEAD,
            title?.let(::oneLine)?.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
        val total = voice.segments.size
        val body = voice.segments.mapIndexed { index, segment ->
            val chunks = RichVoice.splitFences(segment.text).mapNotNull { (isCode, language, chunk) ->
                if (isCode) codeSection(language, chunk) else shapeProse(chunk)
            }
            listOfNotNull(
                labelOf(index, total, segment.afterTool).takeIf { it.isNotEmpty() },
                chunks.joinToString("\n\n").takeIf { it.isNotBlank() },
            ).joinToString("\n")
        }.filter { it.isNotBlank() }.joinToString("\n\n")
        val rule = "─".repeat(ruleFor(heading))
        return CarbonCard(normalize("$heading\n$rule\n\n$body"), language = null)
    }

    /**
     * A BORN MESSAGE as a card: the message's HTML (classic or rich — the
     * bot only builds those two dialects) walked into prose, code sections
     * and box tables. Null when nothing the phone could show is left.
     *
     * A message that is ONE code block rides its own language, so the
     * highlighter paints it; a mixed body rides [CarbonCard.language] null
     * (the neutral grammar).
     */
    fun message(html: String): CarbonCard? {
        val meaningful = walk(html).filterNot { it is Item.Prose && it.text.isBlank() }
        if (meaningful.isEmpty()) return null
        val solo = meaningful.singleOrNull() as? Item.Code
        val text = meaningful.joinToString("\n\n") { item ->
            when (item) {
                is Item.Prose -> item.text
                is Item.Code -> if (solo != null) item.body.trim('\n') else codeSection(item.language, item.body)
                is Item.Table -> boxTable(item.rows)
            }
        }
        val card = normalize(text)
        return card.takeIf { it.isNotBlank() }?.let { CarbonCard(it, solo?.language) }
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

    /** Every emoji the fleet's texts carry, gone before the canvas sees them. */
    internal fun stripEmoji(text: String): String {
        val out = StringBuilder(text.length)
        text.codePoints().forEach { cp -> if (!isEmoji(cp)) out.appendCodePoint(cp) }
        return out.toString()
    }

    // ---- the walk: HTML → prose / code / table items ----------------------

    private sealed interface Item {
        data class Prose(val text: String) : Item
        data class Code(val body: String, val language: String?) : Item
        data class Table(val rows: List<List<String>>) : Item
    }

    /** The fold's cursor: where the last block ended and what came before it. */
    private data class Walk(val at: Int, val items: List<Item>)

    private fun walk(html: String): List<Item> {
        val matches = BLOCK.findAll(html).toList()
        val walked = matches.fold(Walk(0, emptyList())) { acc, match ->
            Walk(
                at = match.range.last + 1,
                items = acc.items + Item.Prose(proseOf(html.substring(acc.at, match.range.first))) + blockOf(match),
            )
        }
        return walked.items + Item.Prose(proseOf(html.substring(walked.at)))
    }

    private fun blockOf(match: MatchResult): Item {
        val body = match.groupValues[2]
        return if (match.groupValues[1].equals("pre", ignoreCase = true)) preOf(body) else tableOf(body)
    }

    private fun preOf(body: String): Item {
        val fenced = CODE_CLASS.find(body)
        val language = fenced?.groupValues?.get(1)?.let(::oneLine)?.takeIf { it.isNotEmpty() }
        val code = unescape(tagsOff(fenced?.groupValues?.get(2) ?: body))
        // A PRE THAT IS A NU BOX TABLE is a table, not code: the card paints
        // it as a box (the owner's «tables super nice»), never as broken art.
        val table = code.takeIf { language == null }
            ?.let(NuTable::parse)
            ?.filterIsInstance<NuTable.Segment.Table>()
            ?.firstOrNull()
        return table?.let { Item.Table(it.rows) } ?: Item.Code(code, language)
    }

    private fun tableOf(body: String): Item = Item.Table(
        TR.findAll(body).map { row ->
            CELL.findAll(row.groupValues[1]).map { cell ->
                oneLine(unescape(tagsOff(cell.groupValues[1])))
            }.toList()
        }.toList(),
    )

    /** The prose between blocks: `<br>` is a line break, tags fall, entities return. */
    private fun proseOf(html: String): String = shapeProse(unescape(tagsOff(BR.replace(html, "\n"))))

    private fun tagsOff(html: String): String = TAGS.replace(html, "")

    private fun unescape(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")

    // ---- prose shaping ----------------------------------------------------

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

    /** One cell: one line, inline markers off, emoji gone. */
    private fun shapeCell(cell: String): String = shapeInline(oneLine(cell))

    /** The inline markers a canvas cannot draw: emphasis, ticks, links. */
    private fun shapeInline(text: String): String {
        val links = LINK.replace(text) { match -> "${match.groupValues[1]} (${match.groupValues[2]})" }
        val bold = BOLD.replace(links, "$1")
        return stripEmoji(TICK.replace(bold, "$1")).trim()
    }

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

    // ---- code sections ----------------------------------------------------

    /** A fenced block inside a mixed card: a labeled rail, the code verbatim. */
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

    // ---- the labels and the rules ----------------------------------------

    private fun labelOf(index: Int, total: Int, afterTool: String?): String = when {
        total == 1 -> ""
        index == total - 1 -> "● Answer"
        afterTool != null -> "▸ Step ${index + 1} · after ${oneLine(afterTool)}"
        else -> "▸ Step ${index + 1}"
    }

    private fun ruleFor(heading: String): Int = PyText.cpLength(heading).coerceIn(RULE_MIN, RULE)

    // ---- the small laws ---------------------------------------------------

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

    /** Emoji and their joiners: no glyph, no place on the canvas. */
    private fun isEmoji(cp: Int): Boolean =
        cp in EMOJI_SUPPLEMENTARY || cp in EMOJI_SYMBOLS || cp in EMOJI_STARS ||
            cp in EMOJI_TECH || cp == ZWJ || cp in VARIATION_SELECTORS

    private const val PIPE = '|'
    private const val ZWJ = 0x200D
    private const val RULE_WIDE = 100
    private const val RULE_TAIL = 4

    // The ranges of the emoji planes the fleet's texts use; ASCII and the
    // geometric glyphs (◆ ▸ ● ■ • → ─ │) sit OUTSIDE them on purpose.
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

    /** Border and wall glyphs a nu table opens with, across its themes. */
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
