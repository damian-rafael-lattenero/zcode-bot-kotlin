package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.ChannelClient
import dev.lattenero.bot.channel.ChannelQuery
import dev.lattenero.bot.channel.QueryAnswer
import dev.lattenero.bot.contracts.PyText
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.json.JsonObject

private val log = KotlinLogging.logger {}

/**
 * /gitdiff's command edge — the glue the daemon's dispatcher calls: the
 * active conversation's workspace from BotStatus, the working tree from
 * [GitDiffEdge], and the list message with its file rows ([GitDiff] renders
 * the words and the keyboard; [GitDiffTaps] owns what the buttons do).
 *
 * Every refusal is a value with its reason: the channel down, no active
 * conversation, or git's own first stderr line — never an invented list.
 */
internal object GitDiffCommands {

    /** What /gitdiff answers: the HTML words and the file rows' keyboard (null = no rows). */
    data class Reply(val text: String, val markup: JsonObject?)

    private const val NO_CONVERSATION = "📭 No active conversation — /tasks and tap a row first."
    private const val DOWN = "📡 The channel to the app is down — /gitdiff needs the workspace."
    private const val FAIL_LEAD = "⚠️ /gitdiff failed: "

    private fun fail(code: String, message: String): String = "⚠️ /gitdiff failed ($code): $message"
    private fun listLog(count: Int, root: String): String = "gitdiff: listed $count file(s) from $root"

    /** The command: read the active workspace, list its changed files, register the rows. */
    suspend fun now(client: ChannelClient, menu: GitDiffMenu): Reply =
        when (val answer = client.query(ChannelQuery.BotStatus)) {
            is QueryAnswer.Ok -> {
                val active = activeConversationOf(answer.resultJson)
                if (active == null) {
                    Reply(NO_CONVERSATION, null)
                } else {
                    of(active.workspacePath, menu)
                }
            }
            QueryAnswer.Unavailable -> Reply(DOWN, null)
            is QueryAnswer.Failed -> Reply(fail(answer.code, PyText.esc(answer.message)), null)
        }

    private fun of(workspace: String, menu: GitDiffMenu): Reply =
        when (val loaded = GitDiffEdge.tree(workspace)) {
            is GitDiffEdge.TreeResult.Ok -> {
                val listed = loaded.tree.changes.take(GitDiff.MAX_LISTED)
                val ids = listed.map { change -> menu.register(loaded.root, loaded.tree.base, change) }
                log.info { listLog(loaded.tree.changes.size, loaded.root) }
                Reply(GitDiff.renderList(loaded.tree, loaded.root), GitDiff.keyboard(listed, ids))
            }
            is GitDiffEdge.TreeResult.Failed -> Reply(FAIL_LEAD + PyText.esc(loaded.reason), null)
        }
}
