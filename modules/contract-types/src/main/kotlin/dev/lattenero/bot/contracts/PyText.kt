package dev.lattenero.bot.contracts

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The Python text primitives the renderers are built on, ported exactly —
 * the parity gate diffs these strings byte for byte against what the
 * Python bot sends (utils/formatting.py, messages.py). Shared by the
 * spectator renderer and the transport (html_truncate, json.dumps of
 * markup params).
 */
// One function per Python primitive — the count is the port's shape.
@Suppress("TooManyFunctions")
object PyText {

    /** esc(): HTML for Telegram's parse_mode. Single source, verbatim. */
    fun esc(s: String?): String =
        (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** Python len() counts code points; Kotlin's length counts UTF-16 units. */
    fun cpLength(s: String): Int = if (s.isEmpty()) 0 else s.codePointCount(0, s.length)

    /** Python slicing s[:n] — never splits a surrogate pair. */
    fun take(s: String, n: Int): String =
        if (n >= cpLength(s)) {
            s
        } else {
            buildString { s.codePoints().limit(n.toLong()).forEach { appendCodePoint(it) } }
        }

    /**
     * The greedy slicing loop as a fold: consecutive [take] pieces until the
     * string is exhausted — the pieces CONCATENATE to the whole, byte for byte.
     */
    fun chunks(s: String, n: Int): List<String> {
        tailrec fun go(rest: String, acc: List<String>): List<String> {
            if (rest.isEmpty()) return acc
            val piece = take(rest, n)
            return go(rest.substring(piece.length), acc + piece)
        }
        return go(s, emptyList())
    }

    /** str.splitlines()'s FULL boundary set, not just \n — one source of truth. */
    private const val LINE_BREAK_CHARS = "\n\r\u000B\u000C\u001C\u001D\u001E\u0085\u2028\u2029"

    /** The boundaries as one pattern: `\r\n` is a SINGLE boundary (alternation order is the law). */
    private val LINE_BOUNDARY = Regex("\\r\\n|[$LINE_BREAK_CHARS]")

    /** str.splitlines(): the FULL boundary set, not just \n. */
    fun splitLines(s: String): List<String> = when {
        s.isEmpty() -> emptyList()
        // a text closing with a boundary has no trailing empty line (Python's rule)
        s.last() in LINE_BREAK_CHARS -> s.split(LINE_BOUNDARY).dropLast(1)
        else -> s.split(LINE_BOUNDARY)
    }

    /** Python str.strip() / s.isspace() whitespace set. */
    private val PY_WS = charArrayOf(
        ' ', '\t', '\n', '\u000B', '\u000C', '\r', '\u001C', '\u001D', '\u001E', '\u001F', '\u0085',
        '\u00A0', '\u1680', '\u2000', '\u2001', '\u2002', '\u2003', '\u2004', '\u2005', '\u2006',
        '\u2007', '\u2008', '\u2009', '\u200A', '\u2028', '\u2029', '\u202F', '\u205F', '\u3000',
    )

    fun strip(s: String): String = s.trim { it in PY_WS }

    /** re.sub(r"\s+", " ", s) with Python's \s semantics (the full unicode set). */
    private val PY_WS_RUN = Regex(
        "[\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000" +
            "\\u0085\\x1c-\\x1f]+",
    )

    fun preview(s: String, limit: Int): String {
        val collapsed = PY_WS_RUN.replace(s, " ").trim { it in PY_WS }
        return if (cpLength(collapsed) > limit) take(collapsed, limit) + "…" else collapsed
    }

    /**
     * THE FILENAME LAW (live card v2 §6): a path that fits rides unchanged;
     * one too long elides DIRECTORIES from the LEFT («…/dir/basename») —
     * the final basename + extension always complete, byte for byte. A
     * basename alone longer than the budget is the CALLER's problem (the
     * result may exceed it): the helper never cuts inside the basename.
     */
    // one guard per early exit (fits / no dirs) + the candidates' verdict — the law's own shape
    @Suppress("ReturnCount")
    fun elidePath(path: String, maxCp: Int): String {
        if (cpLength(path) <= maxCp) return path
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return path
        val base = parts.last()
        val dirs = parts.dropLast(1)
        // the LONGEST candidate that fits wins (the minimum elision); none
        // fits → the bare basename under «…/» (still never cut inside it)
        val candidates = (0..dirs.size).map { drop ->
            val kept = dirs.drop(drop)
            val head = if (kept.isEmpty()) "" else kept.joinToString("/") + "/"
            "…/$head$base"
        }
        return candidates.firstOrNull { cpLength(it) <= maxCp } ?: candidates.last()
    }

    /** The longest RAW prefix whose ESCAPE fits [capHtml] (audit 20/10): binary search, esc() is monotone. */
    fun htmlClip(text: String, capHtml: Int): String {
        if (cpLength(esc(text)) <= capHtml) return text
        // the binary search as a tail-recursive fold: the invariant is the half-open window
        tailrec fun deepestFit(low: Int, high: Int): Int =
            if (low >= high) {
                low
            } else {
                val mid = (low + high + 1) / 2
                if (cpLength(esc(take(text, mid))) <= capHtml) deepestFit(mid, high) else deepestFit(low, mid - 1)
            }
        return take(text, deepestFit(0, cpLength(text)))
    }

    /** str(x or ""): null/JSON-null → "", strings as-is, numbers as their literal. */
    fun pyStr(el: JsonElement?): String = when {
        el == null || el is JsonNull -> ""
        el is JsonPrimitive && el.isString -> el.content
        el is JsonPrimitive -> el.content
        else -> el.toString()
    }

    /** Python truthiness: JSON false/null/""/0 are falsy, everything else truthy. */
    fun truthy(el: JsonElement?): Boolean = when (el) {
        null, JsonNull -> false
        is JsonPrimitive -> when {
            el.isString -> el.content.isNotEmpty()
            el.content == "false" -> false
            el.content == "0" || el.content == "0.0" -> false
            else -> true
        }

        else -> true
    }

    /** json.dumps(x, ensure_ascii=False): separators are ", " and ": ", non-ASCII stays raw. */
    fun jsonDumps(el: JsonElement): String = when (el) {
        is JsonObject -> el.entries.joinToString(", ", "{", "}") { "${pyQuote(it.key)}: ${jsonDumps(it.value)}" }

        is JsonArray -> el.joinToString(", ", "[", "]") { jsonDumps(it) }

        is JsonPrimitive -> if (el.isString) pyQuote(el.content) else el.content
    }

    private fun pyQuote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < SPACE_CP) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.append("\"").toString()
    }

    private const val SPACE_CP = 0x20
}
