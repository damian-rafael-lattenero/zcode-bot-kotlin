package dev.lattenero.bot.daemon

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

private val log = KotlinLogging.logger {}

/**
 * THE GIT EDGE — the only place /gitdiff runs a process. The working tree is
 * read once through `git status --porcelain=v2 --branch -z` and parsed by
 * [GitDiff.parsePorcelainV2Z]; a file's patch comes from `git diff` against
 * the tree's base (HEAD, or the empty tree on an unborn branch). An
 * untracked file has no HEAD side, so its text is read straight from disk
 * and numbered as additions.
 *
 * Bounded like the other subprocess edges: absolute binary (launchd's PATH
 * is narrow), a budget that destroys a stuck process, output redirected to
 * temp files (a full pipe could deadlock the wait), and every failure a
 * value — nothing here throws at its caller.
 */
@Suppress("TooManyFunctions") // the edge's table: tree, diffOf, the run ladder and its reason words
internal object GitDiffEdge {

    /** The system git — present on macOS and the CI runner; launchd's PATH is narrow. */
    const val GIT: String = "/usr/bin/git"

    /** The process budget: a stuck git is destroyed, never the poller's turn. */
    const val BUDGET_SECONDS: Long = 10L

    /** An untracked file larger than this is refused, never loaded whole. */
    const val MAX_UNTRACKED_BYTES: Long = 1_000_000L

    private const val BYTES_K = 1024L
    private const val NUL_BYTE: Byte = 0
    private const val GIT_DIR = "-C"
    private const val NO_BRANCH = "?"

    private const val GIT_REV_PARSE = "rev-parse"
    private const val SHOW_TOPLEVEL = "--show-toplevel"
    private const val GIT_STATUS = "status"
    private const val GIT_DIFF = "diff"
    private const val PORCELAIN_V2 = "--porcelain=v2"
    private const val BRANCH = "--branch"
    private const val NUL_TERMINATED = "-z"
    private const val UNTRACKED_ALL = "--untracked-files=all"
    private const val NO_COLOR = "--no-color"
    private const val NO_EXT_DIFF = "--no-ext-diff"
    private const val DETECT_RENAMES = "-M"
    private const val UNIFIED_CONTEXT = "-U3"
    private const val PATHSPEC_END = "--"

    private const val NOT_A_REPO_MARK = "not a git repository"
    private const val NOT_A_REPO_LEAD = "not a git repository: "
    private const val FATAL_PREFIX = "fatal: "
    private const val ERROR_PREFIX = "error: "
    private const val EXIT_LEAD = "git exited with code "
    private const val TIMEOUT_LEAD = "git timed out after "
    private const val TIMEOUT_TAIL = "s"
    private const val TOO_LARGE_LEAD = "the file is "
    private const val TOO_LARGE_MID = "K — over the "
    private const val TOO_LARGE_TAIL = "K image cap"
    private const val OUT_PREFIX = "gitdiff-out"
    private const val ERR_PREFIX = "gitdiff-err"
    private const val TMP_SUFFIX = ".tmp"

    private fun treeLog(n: Int, root: String, branch: String): String = "gitdiff: $n file(s) in $root on $branch"
    private fun untrackedLog(path: String): String = "gitdiff: reading untracked $path for its numbered addition"
    private fun timeoutLog(command: String): String = "gitdiff: git $command TIMED OUT after ${BUDGET_SECONDS}s"

    /** One status read's answer: the git root and the parsed tree, or the honest refusal. */
    sealed interface TreeResult {
        data class Ok(val root: String, val tree: GitDiff.Tree) : TreeResult
        data class Failed(val reason: String) : TreeResult
    }

    /** One file's diff as the picture pipeline consumes it. */
    sealed interface FileDiff {
        /** The numbered diff text ([DiffShot]'s format). */
        data class Numbered(val text: String) : FileDiff

        /** Git reports a binary file — no line text exists to draw. */
        data object Binary : FileDiff

        /** The file matches the base now (or a rename with no line changes). */
        data object Empty : FileDiff

        /** Git or the disk refused — the reason is the honest word. */
        data class Failed(val reason: String) : FileDiff
    }

    /**
     * The workspace's working tree: the repo root (`git rev-parse
     * --show-toplevel` — status run in a subdirectory lists paths relative
     * to that subdirectory), the branch, the base and every changed path.
     */
    @Suppress("ReturnCount") // one exit per honest tier: root, status — each names its failure
    fun tree(workspace: String): TreeResult {
        val root = when (val top = run(workspace, listOf(GIT_REV_PARSE, SHOW_TOPLEVEL))) {
            is Run.Ok -> top.out.trim().takeIf { it.isNotEmpty() }
                ?: return TreeResult.Failed(notRepo(workspace))
            is Run.Failed -> return TreeResult.Failed(rootFailure(workspace, top))
            is Run.Unavailable -> return TreeResult.Failed(top.reason)
        }
        return when (val status = run(root, listOf(GIT_STATUS, PORCELAIN_V2, BRANCH, NUL_TERMINATED, UNTRACKED_ALL))) {
            is Run.Ok -> {
                val tree = GitDiff.parsePorcelainV2Z(status.out)
                log.info { treeLog(tree.changes.size, root, tree.branch ?: NO_BRANCH) }
                TreeResult.Ok(root, tree)
            }
            is Run.Failed -> TreeResult.Failed(failureReason(status))
            is Run.Unavailable -> TreeResult.Failed(status.reason)
        }
    }

    /** The file's diff against [base]: `git diff` for a tracked path, the disk's text for an untracked one. */
    fun diffOf(workspace: String, base: GitDiff.Base, change: GitDiff.Change): FileDiff =
        if (change.kind == GitDiff.ChangeKind.UNTRACKED) {
            untracked(workspace, change)
        } else {
            tracked(workspace, base, change)
        }

    private fun tracked(workspace: String, base: GitDiff.Base, change: GitDiff.Change): FileDiff {
        // a rename/copy's pathspec carries BOTH paths so git pairs them and
        // the diff shows the changed lines, never a whole-file addition
        val paths = listOfNotNull(change.from, change.path).distinct()
        val argv = listOf(GIT_DIFF, NO_COLOR, NO_EXT_DIFF, DETECT_RENAMES, UNIFIED_CONTEXT, base.rev, PATHSPEC_END) +
            paths
        return when (val diff = run(workspace, argv)) {
            is Run.Ok -> classify(diff.out)
            is Run.Failed -> FileDiff.Failed(failureReason(diff))
            is Run.Unavailable -> FileDiff.Failed(diff.reason)
        }
    }

    private fun classify(unified: String): FileDiff = when {
        GitDiff.isBinary(unified) -> FileDiff.Binary
        else -> numberedOrEmpty(GitDiff.numberedDiff(unified))
    }

    private fun numberedOrEmpty(numbered: String): FileDiff =
        if (numbered.isBlank()) FileDiff.Empty else FileDiff.Numbered(GitDiff.capLines(numbered))

    @Suppress("ReturnCount") // one exit per honest shape: missing, oversized, binary, empty, numbered
    private fun untracked(workspace: String, change: GitDiff.Change): FileDiff {
        val file = File(workspace, change.path)
        log.debug { untrackedLog(change.path) }
        if (!file.isFile) return FileDiff.Empty
        if (file.length() > MAX_UNTRACKED_BYTES) {
            val sizeK = file.length() / BYTES_K
            val capK = MAX_UNTRACKED_BYTES / BYTES_K
            return FileDiff.Failed(TOO_LARGE_LEAD + sizeK + TOO_LARGE_MID + capK + TOO_LARGE_TAIL)
        }
        val bytes = file.readBytes()
        if (bytes.any { it == NUL_BYTE }) return FileDiff.Binary
        return numberedOrEmpty(GitDiff.addedNumbered(bytes.toString(Charsets.UTF_8)))
    }

    private fun notRepo(workspace: String): String = NOT_A_REPO_LEAD + workspace

    private fun rootFailure(workspace: String, failed: Run.Failed): String =
        if (failed.err.contains(NOT_A_REPO_MARK)) notRepo(workspace) else failureReason(failed)

    /** The first non-blank stderr line, the `fatal:`/`error:` prefix stripped; the exit code when silent. */
    private fun failureReason(failed: Run.Failed): String {
        val first = failed.err.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        val clean = first.removePrefix(FATAL_PREFIX).removePrefix(ERROR_PREFIX)
        return clean.ifEmpty { EXIT_LEAD + failed.exit }
    }

    // ---- the process edge ------------------------------------------------

    private sealed interface Run {
        data class Ok(val out: String) : Run
        data class Failed(val exit: Int, val err: String) : Run
        data class Unavailable(val reason: String) : Run
    }

    /** One bounded git invocation; stdout/stderr land in temp files so no pipe can fill and stall the wait. */
    @Suppress("ReturnCount") // one exit per outcome: finished, failed, timed out
    private fun run(workspace: String, args: List<String>): Run {
        val outFile = try {
            Files.createTempFile(OUT_PREFIX, TMP_SUFFIX).toFile()
        } catch (e: IOException) {
            return Run.Unavailable(e.message ?: e::class.simpleName.orEmpty())
        }
        val errFile = try {
            Files.createTempFile(ERR_PREFIX, TMP_SUFFIX).toFile()
        } catch (e: IOException) {
            outFile.delete()
            return Run.Unavailable(e.message ?: e::class.simpleName.orEmpty())
        }
        return try {
            val process = ProcessBuilder(listOf(GIT, GIT_DIR, workspace) + args)
                .redirectOutput(outFile)
                .redirectError(errFile)
                .start()
            when {
                !process.waitFor(BUDGET_SECONDS, TimeUnit.SECONDS) -> {
                    process.destroyForcibly()
                    log.warn { timeoutLog(args.firstOrNull() ?: "") }
                    Run.Unavailable(TIMEOUT_LEAD + BUDGET_SECONDS + TIMEOUT_TAIL)
                }
                process.exitValue() == 0 -> Run.Ok(outFile.readText())
                else -> Run.Failed(process.exitValue(), errFile.readText())
            }
        } catch (e: IOException) {
            Run.Unavailable(e.message ?: e::class.simpleName.orEmpty())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Run.Unavailable(e.message ?: e::class.simpleName.orEmpty())
        } finally {
            outFile.delete()
            errFile.delete()
        }
    }
}
