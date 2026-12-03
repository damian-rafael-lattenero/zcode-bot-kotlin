package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText

/**
 * THE DESIGNED CARD (the owner, 3/12: «like carbon, like markdown with
 * titles subtitles, colours, highlights» [translated]): one [CarbonDoc] as a
 * self-contained HTML page — the teal canvas, a titled card, markdown prose,
 * real tables — painted by headless Chrome ([dev.lattenero.bot.daemon.HtmlPress]).
 *
 * Pure: document in, HTML out. Code blocks ride placeholders
 * (`<pre class="carbon-src" data-lang=…>`); the render script replaces each
 * with Shiki's highlighted HTML before the screenshot, so the Kotlin core
 * never depends on a highlighter. Diffs are painted here — their `+`/`−`
 * lines become colored rows, no highlighter needed.
 *
 * The earlier laws survive: no window chrome (the owner, 25/11), the teal
 * palette (`#0B3B3C`), no up-front wrapping (a long line widens the card;
 * the edge's last resort wraps), and nothing is dropped.
 */
// The card's whole design surface: the head, the blocks, tables, the
// markdown parser and the CSS — one home (the render-kernel pattern).
@Suppress("TooManyFunctions")
object CarbonHtml {

    /** The whole page for [doc]. */
    fun of(doc: CarbonDoc): String = buildString {
        append("<!doctype html><html><head><meta charset=\"utf-8\"><style>")
        append(CSS)
        append("</style></head><body><div class=\"card\">")
        append(head(doc))
        doc.blocks.forEach { append(block(it)) }
        append("<div class=\"foot\"><span>zcode · mirror bot</span><span>")
        append(PyText.esc(doc.badge ?: ""))
        append("</span></div>")
        append("</div></body></html>")
    }

    /** The card's head: title (with its glyph), subtitle, badge. */
    private fun head(doc: CarbonDoc): String = buildString {
        val title = doc.title?.takeIf { it.isNotBlank() }
        val subtitle = doc.subtitle?.takeIf { it.isNotBlank() }
        val badge = doc.badge?.takeIf { it.isNotBlank() }
        if (title == null && subtitle == null && badge == null) return@buildString
        append("<div class=\"head\"><div>")
        if (title != null) {
            append("<div class=\"title\">")
            doc.symbol?.let { append("<span class=\"glyph\">").append(PyText.esc(it)).append("</span>") }
            append(PyText.esc(title)).append("</div>")
        }
        if (subtitle != null) append("<div class=\"sub\">").append(PyText.esc(subtitle)).append("</div>")
        append("</div>")
        if (badge != null) append("<div class=\"badge\">").append(PyText.esc(badge)).append("</div>")
        append("</div>")
    }

    private fun block(block: CardBlock): String = when (block) {
        is CardBlock.Heading -> heading(block)
        is CardBlock.Prose -> "<div class=\"prose\">" + markdown(block.text) + "</div>"
        is CardBlock.Code -> codeBlock(block)
        is CardBlock.Table -> table(block.rows)
    }

    private fun heading(block: CardBlock.Heading): String {
        val extra = if (block.kind == CardHeading.ANSWER) " answer" else ""
        return "<div class=\"step$extra\"><span class=\"dot\"></span>" + PyText.esc(block.text) + "</div>"
    }

    // ---- code -------------------------------------------------------------

    /** A code card: a head (language, lines), then the body — Shiki's placeholder or painted diff lines. */
    private fun codeBlock(block: CardBlock.Code): String = buildString {
        val language = block.language?.let(::slug)?.takeIf { it.isNotEmpty() }
        val lines = block.text.lines()
        append("<div class=\"code\"><div class=\"code-head\"><span>")
        append(PyText.esc(language ?: "code"))
        append("</span><span>").append(lines.size).append(" lines</span></div>")
        if (language == DIFF) {
            append("<pre class=\"diff\">")
            lines.forEach { line ->
                val cls = when {
                    line.startsWith("+") -> "add"
                    line.startsWith("-") || line.startsWith("−") -> "del"
                    else -> "ctx"
                }
                append("<span class=\"dl ").append(cls).append("\">")
                append(PyText.esc(line))
                append("</span>")
            }
            append("</pre>")
        } else {
            // the placeholder the render script replaces with Shiki's HTML
            append("<pre class=\"carbon-src\" data-lang=\"")
            append(PyText.esc(language ?: "text"))
            append("\">")
            append(PyText.esc(block.text))
            append("</pre>")
        }
        append("</div>")
    }

    private fun slug(language: String): String =
        language.trim().lowercase().filter { it.isLetterOrDigit() || it in "+#.-" }

    // ---- tables -----------------------------------------------------------

    @Suppress("ReturnCount") // each guard names an empty shape: no rows, no columns
    private fun table(rows: List<List<String>>): String {
        if (rows.isEmpty()) return ""
        val columns = rows.maxOf { it.size }
        if (columns == 0) return ""
        val grid = rows.map { row -> List(columns) { at -> row.getOrElse(at) { "" } } }
        val numeric = List(columns) { at ->
            val body = grid.drop(1)
            body.isNotEmpty() && body.all { NUMERIC.matches(it[at].trim()) }
        }
        return buildString {
            append("<table>")
            grid.forEachIndexed { index, row ->
                append("<tr>")
                row.forEachIndexed { at, cell ->
                    val tag = if (index == 0) "th" else "td"
                    val extra = if (index > 0 && numeric[at]) " class=\"num\"" else ""
                    append("<").append(tag).append(extra).append(">")
                    append(PyText.esc(cell))
                    append("</").append(tag).append(">")
                }
                append("</tr>")
            }
            append("</table>")
        }
    }

    // ---- markdown ---------------------------------------------------------

    /** Markdown lines → HTML blocks: headings, lists, quotes, paragraphs, inline marks. */
    internal fun markdown(text: String): String = blocks(PyText.splitLines(text))

    private fun blocks(lines: List<String>): String = when {
        lines.isEmpty() -> ""
        lines.first().isBlank() -> blocks(lines.drop(1))
        else -> {
            val first = lines.first()
            when {
                HEADING.matches(first.trimStart()) ->
                    subhead(first.trimStart().dropWhile { it == '#' || it == ' ' }) + blocks(lines.drop(1))

                isBullet(first) -> list(lines, "ul", ::isBullet, ::bulletText)
                isOrdered(first) -> list(lines, "ol", ::isOrdered, ::bulletText)
                isQuote(first) -> quote(lines)
                else -> paragraph(lines)
            }
        }
    }

    private fun list(lines: List<String>, tag: String, matches: (String) -> Boolean, text: (String) -> String): String {
        val end = lines.indexOfFirst { !matches(it) }.let { if (it < 0) lines.size else it }
        val items = lines.take(end).joinToString("") { line -> "<li>" + inline(text(line)) + "</li>" }
        return "<$tag>$items</$tag>" + blocks(lines.drop(end))
    }

    private fun quote(lines: List<String>): String {
        val end = lines.indexOfFirst { !isQuote(it) }.let { if (it < 0) lines.size else it }
        val body = lines.take(end).joinToString("<br>") { inline(bulletText(it)) }
        return "<blockquote>$body</blockquote>" + blocks(lines.drop(end))
    }

    private fun paragraph(lines: List<String>): String {
        val end = lines.indexOfFirst { it.isBlank() || isBlockStart(it) }.let { if (it <= 0) lines.size else it }
        val body = lines.take(end).joinToString("<br>") { inline(it.trimEnd()) }
        return "<p>$body</p>" + blocks(lines.drop(end))
    }

    private fun subhead(text: String): String = "<div class=\"subhead\">" + inline(text) + "</div>"

    private fun isBlockStart(line: String): Boolean =
        HEADING.matches(line.trimStart()) || isBullet(line) || isOrdered(line) || isQuote(line)

    private fun isBullet(line: String): Boolean = BULLET.matches(line.trimStart())

    private fun isOrdered(line: String): Boolean = ORDERED.matches(line.trimStart())

    private fun isQuote(line: String): Boolean = line.trimStart().startsWith(">")

    /** The item's words: the marker and its space fall. */
    private fun bulletText(line: String): String {
        val trimmed = line.trimStart()
        return when {
            isQuote(trimmed) -> trimmed.removePrefix(">").trimStart()
            ORDERED.matches(trimmed) -> trimmed.substringAfter(' ').trimStart()
            else -> trimmed.drop(1).trimStart()
        }
    }

    private data class Inline(val at: Int, val out: String)

    /**
     * THE INLINE MARKS: `**bold**`, `` `code` ``, `[text](url)` — escaped
     * first, so a message can never inject markup.
     */
    private fun inline(text: String): String {
        val built = INLINE.findAll(text).fold(Inline(0, "")) { acc, match ->
            val head = acc.out + PyText.esc(text.substring(acc.at, match.range.first))
            val piece = when {
                match.groupValues[1].isNotEmpty() ->
                    "<strong>" + PyText.esc(match.groupValues[1]) + "</strong>"
                match.groupValues[2].isNotEmpty() ->
                    "<code>" + PyText.esc(match.groupValues[2]) + "</code>"
                else -> "<a href=\"" + PyText.esc(match.groupValues[4]) + "\">" +
                    PyText.esc(match.groupValues[3]) + "</a>"
            }
            Inline(match.range.last + 1, head + piece)
        }
        return built.out + PyText.esc(text.substring(built.at))
    }

    // ---- the palette ------------------------------------------------------

    private const val DIFF = "diff"

    private val HEADING = Regex("^#{1,6}\\s+\\S.*$")
    private val BULLET = Regex("^[-*•]\\s+\\S.*$")
    private val ORDERED = Regex("^\\d+[.)]\\s+\\S.*$")
    private val NUMERIC = Regex("-?[0-9][0-9.,]*%?")
    private val INLINE = Regex("\\*\\*([^*\\n]+)\\*\\*|`([^`\\n]+)`|\\[([^]]+)]\\(([^)]+)\\)")

    /** The owner's teal, the probe's card (26/11's clean card, no window chrome). */
    private const val CSS = """
:root { --bg1:#0B3B3C; --bg2:#061E1F; --card:rgba(16,44,45,.92); --ink:#DFEDEA;
  --muted:#8FB3AE; --accent:#5EEAD4; --accent2:#FBBF24; }
* { box-sizing:border-box; margin:0; padding:0; }
body { background: radial-gradient(1200px 600px at 15% 0%, #0F4A4B 0%, var(--bg1) 45%, var(--bg2) 100%);
  padding: 54px; font-family: -apple-system, "SF Pro Display", "Helvetica Neue", sans-serif; color: var(--ink); }
.card { width: 1150px; background: var(--card); border: 1px solid rgba(120,235,215,.16);
  border-radius: 22px; padding: 40px 46px 30px;
  box-shadow: 0 30px 80px rgba(0,0,0,.45), inset 0 1px 0 rgba(255,255,255,.05); }
.head { display:flex; align-items:flex-start; justify-content:space-between; gap:24px;
  padding-bottom:22px; border-bottom:1px solid rgba(120,235,215,.14); }
.title { font-size:34px; font-weight:650; letter-spacing:-.02em; }
.title .glyph { color:var(--accent); margin-right:14px; }
.sub { margin-top:8px; font-size:16px; color:var(--muted); }
.badge { font-family:"SF Mono",Menlo,monospace; font-size:12px; font-weight:600; letter-spacing:.12em;
  color:#B9FFF3; border:1px solid rgba(94,234,212,.35); background:rgba(94,234,212,.10);
  padding:10px 14px; border-radius:999px; text-transform:uppercase; white-space:nowrap; }
.step { display:flex; align-items:center; gap:10px; margin-top:26px; font-family:"SF Mono",Menlo,monospace;
  font-size:13px; font-weight:600; letter-spacing:.10em; text-transform:uppercase; color:var(--accent); }
.step .dot { width:8px; height:8px; border-radius:50%; background:var(--accent);
  box-shadow:0 0 14px rgba(94,234,212,.8); }
.step.answer { color:var(--accent2); }
.step.answer .dot { background:var(--accent2); box-shadow:0 0 14px rgba(251,191,36,.7); }
.prose { margin-top:14px; font-size:20px; line-height:1.62; color:#D9E8E5; }
.prose p { margin:0; }
.prose p + p { margin-top:12px; }
.prose ul, .prose ol { margin:10px 0 0 24px; }
.prose li { margin:4px 0; }
.prose blockquote { margin:10px 0 0; padding-left:16px; border-left:3px solid rgba(94,234,212,.5);
  color:#BFDCD7; }
.subhead { margin:18px 0 6px; font-size:15px; font-weight:700; letter-spacing:.02em; color:#B9FFF3; }
.prose code { font-family:"SF Mono",Menlo,monospace; font-size:.86em; background:rgba(94,234,212,.11);
  color:#9DF7E7; padding:2px 7px; border-radius:7px; }
.prose a { color:#5EEAD4; text-decoration:none; border-bottom:1px solid rgba(94,234,212,.4); }
.prose strong { font-weight:700; color:#F2FBF9; }
table { margin-top:16px; width:100%; border-collapse:separate; border-spacing:0;
  border:1px solid rgba(255,255,255,.09); border-radius:12px; overflow:hidden; font-size:17px; }
th { text-align:left; font-family:"SF Mono",Menlo,monospace; font-size:12px; font-weight:600;
  letter-spacing:.10em; text-transform:uppercase; color:var(--muted);
  background:rgba(255,255,255,.035); padding:12px 18px; }
td { padding:11px 18px; border-top:1px solid rgba(255,255,255,.06); color:#CFE2DF; }
tr:nth-child(even) td { background:rgba(255,255,255,.018); }
td.num { text-align:right; font-family:"SF Mono",Menlo,monospace; color:var(--accent2); }
.code { margin-top:18px; background:#071D1E; border:1px solid rgba(255,255,255,.07);
  border-left:3px solid var(--accent); border-radius:12px; overflow:hidden; }
.code-head { display:flex; justify-content:space-between; padding:9px 16px; background:rgba(255,255,255,.03);
  font-family:"SF Mono",Menlo,monospace; font-size:11px; font-weight:600; letter-spacing:.12em;
  color:var(--muted); text-transform:uppercase; }
.code pre { margin:0; padding:16px 18px; font-family:"SF Mono",Menlo,monospace; font-size:15.5px;
  line-height:1.6; color:#D6DEEB; white-space:pre; }
.code pre code { font-family:inherit; }
pre.shiki { background:transparent !important; }
pre.shiki code { counter-reset:line; display:block; }
pre.shiki .line { display:block; }
pre.shiki .line::before { counter-increment:line; content:counter(line); display:inline-block;
  width:2.2em; margin-right:1.2em; text-align:right; color:rgba(214,222,235,.28); }
pre.shiki .line.hl { background:rgba(94,234,212,.09); box-shadow:inset 3px 0 0 var(--accent); }
pre.diff { padding:10px 0; }
.dl { display:block; padding:1px 18px; white-space:pre; }
.dl.add { background:rgba(70,200,120,.12); box-shadow:inset 3px 0 0 #46C878; }
.dl.del { background:rgba(230,90,90,.12); box-shadow:inset 3px 0 0 #E65A5A; }
.dl.ctx { color:#9FB4B0; }
.foot { margin-top:28px; display:flex; justify-content:space-between; color:#6E928D;
  font-family:"SF Mono",Menlo,monospace; font-size:12px; font-weight:500; letter-spacing:.08em; }
"""
}
