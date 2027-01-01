package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.PngRender
import dev.lattenero.bot.channel.PngShots
import dev.lattenero.bot.contracts.PyText
import io.github.oshai.kotlinlogging.KotlinLogging

private val log = KotlinLogging.logger {}

/**
 * THE /gitdiff TAPS — the file list's buttons: `gd:<id>:<view>` re-reads the
 * file's diff FRESH at tap time (the working tree may have moved since the
 * list) and sends it through the same 📸 pipeline the edit diffs use:
 * `s` = the side-by-side drawer ([DiffPng]), `u` = the unified card
 * ([HtmlPress] through [PngTaps]).
 *
 * The edges are injected ([diffOf], [shoot], [say]) so the tap's whole
 * decision table is testable without git, Telegram or a renderer; the photo
 * replies to the list message ([messageId]) like every other shot.
 */
internal class GitDiffTaps(
    private val menu: GitDiffMenu,
    private val shots: PngShots,
    private val diffOf: (GitDiffMenu.Entry) -> GitDiffEdge.FileDiff,
    private val shoot: (suspend (Int) -> String?)?,
    private val say: suspend (String) -> Unit,
) {

    /** One tap: parse the data, look up the file, draw its diff, answer honestly. */
    suspend fun tap(data: String, messageId: Long) {
        val parts = data.removePrefix(GitDiffMenu.PREFIX).split(GitDiffMenu.VIEW_SEP)
        val id = parts.getOrNull(0)?.toIntOrNull()
        val view = parts.getOrNull(1)
        val entry = id?.let(menu::get)
        when {
            entry == null -> say(GitDiffMenu.MISSED)
            view == GitDiffMenu.VIEW_SIDE || view == GitDiffMenu.VIEW_UNIFIED ->
                draw(entry, view == GitDiffMenu.VIEW_UNIFIED, messageId)
            else -> say(UNKNOWN_VIEW)
        }
    }

    @Suppress("ReturnCount") // one exit per honest shape: image door, numbered, binary, empty, failed
    private suspend fun draw(entry: GitDiffMenu.Entry, unified: Boolean, messageId: Long) {
        val send = shoot
        if (send == null) {
            say(IMAGE_DOOR_OFF)
            return
        }
        when (val diff = diffOf(entry)) {
            is GitDiffEdge.FileDiff.Numbered -> {
                val language = if (unified) PngRender.UNIFIED else PngRender.DIFF
                val id = shots.register(PngRender.Shot(diff.text, language, title = entry.change.path))
                if (messageId != 0L) shots.attach(id, messageId)
                log.info { tapLog(entry.change.path, language, id) }
                send(id)?.let { error -> say(error) }
            }
            GitDiffEdge.FileDiff.Binary -> say(
                BINARY_LEAD + CODE_OPEN + PyText.esc(entry.change.path) + CODE_CLOSE + BINARY_TAIL,
            )
            GitDiffEdge.FileDiff.Empty -> say(emptyText(entry.change))
            is GitDiffEdge.FileDiff.Failed -> say(
                FAIL_LEAD + CODE_OPEN + PyText.esc(entry.change.path) + CODE_CLOSE + FAIL_MID +
                    PyText.esc(diff.reason),
            )
        }
    }

    private fun emptyText(change: GitDiff.Change): String {
        val from = change.from
        val path = CODE_OPEN + PyText.esc(change.path) + CODE_CLOSE
        return when {
            from != null && change.kind == GitDiff.ChangeKind.RENAMED ->
                RENAMED_LEAD + path + RENAMED_MID + CODE_OPEN + PyText.esc(from) + CODE_CLOSE + RENAMED_TAIL
            from != null && change.kind == GitDiff.ChangeKind.COPIED ->
                RENAMED_LEAD + path + COPIED_MID + CODE_OPEN + PyText.esc(from) + CODE_CLOSE + RENAMED_TAIL
            else -> EMPTY_LEAD + path + EMPTY_TAIL
        }
    }

    private fun tapLog(path: String, language: String, id: Int): String = "gitdiff tap: $path ($language) -> shot $id"

    private companion object {
        const val UNKNOWN_VIEW = "🤷 Unknown diff view — tap 📸 Side by side or 📸 Unified again."
        const val IMAGE_DOOR_OFF = "📡 The image door is off — no live Telegram api to send a picture."
        const val CODE_OPEN = "<code>"
        const val CODE_CLOSE = "</code>"
        const val BINARY_LEAD = "🖼️ "
        const val BINARY_TAIL = " is binary — no text diff to draw."
        const val EMPTY_LEAD = "📭 "
        const val EMPTY_TAIL = " has no line changes to draw — it matches HEAD now."
        const val RENAMED_LEAD = "🔀 "
        const val RENAMED_MID = " — renamed from "
        const val COPIED_MID = " — copied from "
        const val RENAMED_TAIL = ", no line changes."
        const val FAIL_LEAD = "⚠️ git failed on "
        const val FAIL_MID = ": "
    }
}
