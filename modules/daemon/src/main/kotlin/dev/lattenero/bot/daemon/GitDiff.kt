package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.Keyboards
import dev.lattenero.bot.contracts.PyText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray

/**
 * THE GIT WORKING TREE AS VALUES — /gitdiff's pure half. `parsePorcelainV2Z`
 * reads `git status --porcelain=v2 --branch -z` into a [Tree] once; the
 * phone's list ([renderList]), its file rows ([keyboard]) and the numbered
 * diff the picture drawer reads ([numberedDiff] — `+ 5 │ code`, `- 4 │ code`,
 * `  6 │ code`) all derive from that value.
 *
 * Pure: text in, values out — nothing here runs git or touches disk. The
 * process edge is [GitDiffEdge]; the taps are [GitDiffTaps].
 */
@Suppress("TooManyFunctions") // one pure core: the parse, the list, the keyboard and the numbered diff
internal object GitDiff {

    /** What happened to one path, as the list tags it (the git letter). */
    enum class ChangeKind(val tag: Char) {
        ADDED('A'),
        MODIFIED('M'),
        DELETED('D'),
        RENAMED('R'),
        COPIED('C'),
        CONFLICTED('U'),
        TYPE_CHANGED('T'),
        UNTRACKED('?'),
        OTHER('·');

        companion object {
            /** The kind the diff against HEAD will show: worktree delete first, then the index's news. */
            fun ofXY(x: Char, y: Char): ChangeKind = when {
                y == 'D' || x == 'D' -> DELETED
                x == 'A' -> ADDED
                x == 'R' -> RENAMED
                x == 'C' -> COPIED
                x == 'U' || y == 'U' -> CONFLICTED
                x == 'T' || y == 'T' -> TYPE_CHANGED
                x == 'M' || y == 'M' -> MODIFIED
                y == 'A' -> ADDED
                else -> OTHER
            }
        }
    }

    /** One changed path: the kind, the worktree-relative path, the rename/copy origin. */
    data class Change(val kind: ChangeKind, val path: String, val from: String? = null)

    /** The revision the working tree is compared against: HEAD, or the empty tree on an unborn branch. */
    enum class Base(val rev: String) {
        HEAD("HEAD"),
        EMPTY_TREE("4b825dc642cb6eb9a060e54bf8d69288fbee4904"),
    }

    /** One status read: the branch, the base and every changed path. */
    data class Tree(val branch: String?, val base: Base, val changes: List<Change>)

    /** Files listed with buttons — the keyboard's ceiling (two buttons per row). */
    const val MAX_LISTED: Int = 20

    /** Numbered diff lines kept for one picture (past this the diff is cut, said). */
    const val MAX_LINES: Int = 400

    private const val LABEL_PATH_CAP: Int = 28
    private const val NUL = '\u0000'
    private const val FIELD_SEP = ' '
    private const val BRANCH_HEAD_PREFIX = "# branch.head "
    private const val BRANCH_OID_PREFIX = "# branch.oid "
    private const val HEADER_PREFIX = "# "
    private const val UNTRACKED_PREFIX = "? "
    private const val INITIAL_OID = "(initial)"
    private const val ORDINARY_RECORD = "1"
    private const val RENAME_RECORD = "2"
    private const val UNMERGED_RECORD = "u"
    private const val PATH_AT_ORDINARY = 8
    private const val PATH_AT_RENAME = 9
    private const val PATH_AT_UNMERGED = 10
    private const val XY_FIELD = 1
    private const val XY_INDEX = 0
    private const val XY_WORKTREE = 1
    private const val NO_CHANGE = '.'

    private data class ParseState(
        val branch: String? = null,
        val unborn: Boolean = false,
        val changes: List<Change> = emptyList(),
        val pending: Change? = null,
    )

    /**
     * Parse `git status --porcelain=v2 --branch -z --untracked-files=all`.
     * Tokens are NUL-delimited; a rename/copy record carries its origin in
     * the next token. Malformed tokens are skipped, never guessed.
     */
    fun parsePorcelainV2Z(output: String): Tree {
        val tokens = output.split(NUL).filter { it.isNotEmpty() }
        val state = tokens.fold(ParseState()) { acc, token -> consume(acc, token) }
        val changes = state.pending?.let { state.changes + it } ?: state.changes
        return Tree(
            branch = state.branch,
            base = if (state.unborn) Base.EMPTY_TREE else Base.HEAD,
            changes = changes,
        )
    }

    private fun consume(state: ParseState, token: String): ParseState {
        val pending = state.pending
        if (pending != null) {
            return state.copy(changes = state.changes + pending.copy(from = token), pending = null)
        }
        return when {
            token.startsWith(BRANCH_HEAD_PREFIX) ->
                state.copy(branch = token.removePrefix(BRANCH_HEAD_PREFIX).takeIf { it.isNotBlank() })
            token.startsWith(BRANCH_OID_PREFIX) ->
                state.copy(unborn = token.removePrefix(BRANCH_OID_PREFIX).trim() == INITIAL_OID)
            token.startsWith(HEADER_PREFIX) -> state
            token.startsWith(UNTRACKED_PREFIX) -> state.copy(
                changes = state.changes + Change(ChangeKind.UNTRACKED, token.removePrefix(UNTRACKED_PREFIX)),
            )
            else -> record(state, token)
        }
    }

    private fun record(state: ParseState, token: String): ParseState {
        val fields = token.split(FIELD_SEP)
        return when (fields.firstOrNull()) {
            ORDINARY_RECORD -> ordinary(state, fields, PATH_AT_ORDINARY)
            RENAME_RECORD -> renamed(state, fields)
            UNMERGED_RECORD -> ordinary(state, fields, PATH_AT_UNMERGED)
            else -> state
        }
    }

    private fun ordinary(state: ParseState, fields: List<String>, pathAt: Int): ParseState {
        val xy = fields.getOrNull(XY_FIELD)
        val path = pathOf(fields, pathAt)
        return if (xy == null || path == null) {
            state
        } else {
            state.copy(changes = state.changes + Change(kindOf(xy), path))
        }
    }

    private fun renamed(state: ParseState, fields: List<String>): ParseState {
        val xy = fields.getOrNull(XY_FIELD)
        val path = pathOf(fields, PATH_AT_RENAME)
        return if (xy == null || path == null) {
            state
        } else {
            state.copy(pending = Change(kindOf(xy), path))
        }
    }

    private fun kindOf(xy: String): ChangeKind =
        ChangeKind.ofXY(xy.getOrNull(XY_INDEX) ?: NO_CHANGE, xy.getOrNull(XY_WORKTREE) ?: NO_CHANGE)

    private fun pathOf(fields: List<String>, at: Int): String? =
        if (fields.size <= at) {
            null
        } else {
            fields.subList(at, fields.size).joinToString(FIELD_SEP.toString()).takeIf { it.isNotEmpty() }
        }

    // ---- the list message ---------------------------------------------------

    private const val LIST_TITLE = "🗂 <b>Working tree changes</b> · "
    private const val CLEAN_TITLE = "📭 <b>Working tree clean</b> — nothing changed vs HEAD in "
    private const val CODE_OPEN = "<code>"
    private const val CODE_CLOSE = "</code>"
    private const val BRANCH_OPEN = " ("
    private const val BRANCH_CLOSE = ")"
    private const val COUNT_LEAD = " — "
    private const val FILES_SUFFIX = " file(s)"
    private const val PRE_OPEN = "\n<pre>"
    private const val PRE_CLOSE = "</pre>\n"
    private const val LIST_HINT = "<i>Tap a file: 📸 Side by side or 📸 Unified opens its diff.</i>"
    private const val STATUS_SEP = "  "
    private const val RENAME_ARROW = " → "
    private const val MORE_LEAD = "\n… and "
    private const val MORE_TAIL = " more file(s) not listed"
    private const val PERIOD = "."
    private const val NL = "\n"

    /**
     * The list message (Telegram HTML): header + branch, one aligned line per
     * file (the git letter, a rename shown as `from → path`), the buttons'
     * hint. A clean tree says so; past [maxFiles] the cut is said, never hidden.
     */
    fun renderList(tree: Tree, workspace: String, maxFiles: Int = MAX_LISTED): String {
        val name = workspace.substringAfterLast('/').ifEmpty { workspace }
        val branch = tree.branch?.let { BRANCH_OPEN + it + BRANCH_CLOSE }.orEmpty()
        if (tree.changes.isEmpty()) {
            return CLEAN_TITLE + CODE_OPEN + PyText.esc(name) + CODE_CLOSE + branch + PERIOD
        }
        val listed = tree.changes.take(maxFiles)
        val hidden = tree.changes.size - listed.size
        val lines = listed.joinToString(NL) { lineOf(it) }
        val more = if (hidden > 0) MORE_LEAD + hidden + MORE_TAIL else ""
        return LIST_TITLE + CODE_OPEN + PyText.esc(name) + CODE_CLOSE + branch +
            COUNT_LEAD + tree.changes.size + FILES_SUFFIX + PRE_OPEN + lines + more + PRE_CLOSE + LIST_HINT
    }

    private fun lineOf(change: Change): String {
        val from = change.from
        val shown = if (from == null) {
            PyText.esc(change.path)
        } else {
            PyText.esc(from) + RENAME_ARROW + PyText.esc(change.path)
        }
        return change.kind.tag + STATUS_SEP + shown
    }

    // ---- the keyboard ---------------------------------------------------------

    private const val INLINE_KEYBOARD = "inline_keyboard"
    private const val LABEL_SEP = " · "
    private const val SPACE = " "

    /**
     * The file rows' keyboard: one row per listed file, TWO doors — the
     * side-by-side drawer and the unified card, the same two views a
     * tool-edit diff carries. `gd:<id>:<view>` stays far under the 64-byte
     * callback ceiling. Null when there is nothing to list.
     */
    fun keyboard(changes: List<Change>, ids: List<Int>): JsonObject? {
        if (changes.isEmpty()) return null
        return buildJsonObject {
            putJsonArray(INLINE_KEYBOARD) {
                changes.forEachIndexed { index, change ->
                    val id = ids.getOrNull(index) ?: return@forEachIndexed
                    add(
                        buildJsonArray {
                            add(
                                Keyboards.button(
                                    Keyboards.PNG_SIDE_LABEL + LABEL_SEP + labelOf(change),
                                    GitDiffMenu.PREFIX + id + GitDiffMenu.VIEW_SEP + GitDiffMenu.VIEW_SIDE,
                                ),
                            )
                            add(
                                Keyboards.button(
                                    Keyboards.PNG_UNIFIED_LABEL,
                                    GitDiffMenu.PREFIX + id + GitDiffMenu.VIEW_SEP + GitDiffMenu.VIEW_UNIFIED,
                                ),
                            )
                        },
                    )
                }
            }
        }
    }

    private fun labelOf(change: Change): String =
        change.kind.tag + SPACE + PyText.elidePath(change.path, LABEL_PATH_CAP)

    // ---- the numbered diff ----------------------------------------------------

    private const val HUNK_PREFIX = "@@"
    private const val NO_NEWLINE_PREFIX = "\\"
    private const val MINUS_PREFIX = "-"
    private const val PLUS_PREFIX = "+"
    private const val CONTEXT_PREFIX = " "
    private const val MINUS_LEAD = "- "
    private const val PLUS_LEAD = "+ "
    private const val CONTEXT_LEAD = "  "
    private const val NUMBER_MID = " │ "
    private const val BINARY_FILES = "Binary files "
    private const val BINARY_PATCH = "GIT binary patch"
    private const val CUT_LEAD = "… ("
    private const val CUT_TAIL = " more lines — the diff was cut)"
    private val HUNK = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")

    private data class Numbering(
        val oldNo: Int,
        val newNo: Int,
        val inHunk: Boolean,
        val out: List<String>,
    )

    /**
     * A unified patch as the bot's numbered diff (`+ 5 │ code`, `- 4 │ code`,
     * `  6 │ code` — the format [DiffShot] reads): hunk headers feed the
     * counters, the headers before the first hunk and the no-newline marker
     * are not body. A patch with no body answers the empty string.
     */
    fun numberedDiff(unified: String): String {
        val state = unified.lines().fold(Numbering(0, 0, false, emptyList())) { acc, line -> numberLine(acc, line) }
        return state.out.joinToString(NL)
    }

    private fun numberLine(acc: Numbering, line: String): Numbering = when {
        line.startsWith(HUNK_PREFIX) -> hunkStart(acc, line)
        !acc.inHunk || line.startsWith(NO_NEWLINE_PREFIX) -> acc
        line.startsWith(MINUS_PREFIX) -> acc.copy(
            out = acc.out + bodyLine(MINUS_LEAD, acc.oldNo, line.drop(1)),
            oldNo = acc.oldNo + 1,
        )
        line.startsWith(PLUS_PREFIX) -> acc.copy(
            out = acc.out + bodyLine(PLUS_LEAD, acc.newNo, line.drop(1)),
            newNo = acc.newNo + 1,
        )
        line.startsWith(CONTEXT_PREFIX) -> acc.copy(
            out = acc.out + bodyLine(CONTEXT_LEAD, acc.newNo, line.drop(1)),
            oldNo = acc.oldNo + 1,
            newNo = acc.newNo + 1,
        )
        else -> acc
    }

    private fun hunkStart(acc: Numbering, line: String): Numbering {
        val groups = HUNK.find(line)?.groupValues
        return acc.copy(
            oldNo = groups?.getOrNull(1)?.toIntOrNull() ?: acc.oldNo,
            newNo = groups?.getOrNull(2)?.toIntOrNull() ?: acc.newNo,
            inHunk = true,
        )
    }

    private fun bodyLine(lead: String, number: Int, text: String): String = lead + number + NUMBER_MID + text

    /** A file with no pre-change side: every line is an addition at its real number. */
    fun addedNumbered(content: String): String =
        textLines(content).mapIndexed { index, line -> bodyLine(PLUS_LEAD, index + 1, line) }.joinToString(NL)

    private fun textLines(text: String): List<String> = when {
        text.isEmpty() -> emptyList()
        text.endsWith(NL) -> text.dropLast(1).split(NL)
        else -> text.split(NL)
    }

    /** True when the patch says binary — its body is never line text. */
    fun isBinary(unified: String): Boolean =
        unified.lineSequence().any { it.startsWith(BINARY_FILES) || it.startsWith(BINARY_PATCH) }

    /** The line cap, announced in the body's own tail (the diff is cut, not silently). */
    fun capLines(text: String, maxLines: Int = MAX_LINES): String {
        val lines = text.split(NL)
        if (lines.size <= maxLines) return text
        return lines.take(maxLines).joinToString(NL) + NL + CUT_LEAD + (lines.size - maxLines) + CUT_TAIL
    }
}
