package dev.lattenero.bot.daemon

import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val log = KotlinLogging.logger {}

/**
 * The git edge's integration proof: real git repositories under a temp dir —
 * the working tree's parse (branch, kinds, rename origin, a subdirectory
 * resolving to the repo root), each file's diff (modified, deleted, added,
 * untracked, renamed, binary, unborn) and the honest refusals.
 */
class GitDiffEdgeTest {

    private val dir: File = Files.createTempDirectory("gitdiff-edge").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private fun git(root: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("/usr/bin/git", "-C", root.absolutePath) + args)
            .redirectErrorStream(true)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        val exit = process.waitFor()
        check(exit == 0) { "git ${args.joinToString(" ")} failed ($exit): $out" }
        return out
    }

    private fun repo(name: String = "repo"): File {
        val root = File(dir, name).apply { mkdirs() }
        log.info { "gitdiff edge fixture: ${root.absolutePath}" }
        git(root, "init", "-q", "-b", "work")
        git(root, "config", "user.email", "test@example.com")
        git(root, "config", "user.name", "GitDiff Test")
        return root
    }

    private fun write(root: File, path: String, text: String): File =
        File(root, path).apply {
            parentFile?.mkdirs()
            writeText(text)
        }

    private fun commitAll(root: File, message: String) {
        git(root, "add", "-A")
        git(root, "commit", "-q", "-m", message)
    }

    /** Seed the shared tree: one base commit, then a working tree with one of every state. */
    private fun seeded(): File {
        val root = repo()
        write(root, "mod.txt", "alpha\nbeta\ngamma\n")
        write(root, "gone.txt", "delete me\nline2\n")
        write(root, "oldname.txt", "rename body\nline2\nline3\n")
        commitAll(root, "base")
        write(root, "mod.txt", "alpha\nBETA\ngamma\ndelta\n")
        File(root, "gone.txt").delete()
        git(root, "mv", "oldname.txt", "newname.txt")
        write(root, "newname.txt", "rename body\nCHANGED\nline3\n")
        write(root, "added.txt", "hello\nnew file\n")
        git(root, "add", "added.txt")
        write(root, "untracked.txt", "untracked content\nsecond\n")
        return root
    }

    private fun loaded(root: File): GitDiffEdge.TreeResult.Ok =
        assertIs(GitDiffEdge.tree(root.absolutePath))

    private fun entry(root: File, path: String): GitDiffMenu.Entry {
        val result = loaded(root)
        val change = result.tree.changes.first { it.path == path }
        return GitDiffMenu.Entry(result.root, result.tree.base, change)
    }

    private fun numbered(root: File, path: String): String {
        val e = entry(root, path)
        return assertIs<GitDiffEdge.FileDiff.Numbered>(GitDiffEdge.diffOf(e.workspace, e.base, e.change)).text
    }

    @Test
    fun `tree lists every change kind against HEAD`() {
        val root = seeded()
        val result = loaded(root)
        assertEquals(root.canonicalPath, File(result.root).canonicalPath)
        assertEquals("work", result.tree.branch)
        assertEquals(GitDiff.Base.HEAD, result.tree.base)
        val expected = setOf(
            GitDiff.Change(GitDiff.ChangeKind.ADDED, "added.txt"),
            GitDiff.Change(GitDiff.ChangeKind.DELETED, "gone.txt"),
            GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "mod.txt"),
            GitDiff.Change(GitDiff.ChangeKind.RENAMED, "newname.txt", from = "oldname.txt"),
            GitDiff.Change(GitDiff.ChangeKind.UNTRACKED, "untracked.txt"),
        )
        assertEquals(expected, result.tree.changes.toSet())
    }

    @Test
    fun `a workspace in a subdirectory resolves to the repo root`() {
        val root = seeded()
        val sub = File(root, "sub/nested").apply { mkdirs() }
        val result = loaded(sub)
        assertEquals(root.canonicalPath, File(result.root).canonicalPath)
        assertTrue(result.tree.changes.any { it.path == "mod.txt" }, "${result.tree.changes}")
    }

    @Test
    fun `a modified file is numbered with its real old and new lines`() {
        val root = seeded()
        assertEquals(
            listOf("  1 │ alpha", "- 2 │ beta", "+ 2 │ BETA", "  3 │ gamma", "+ 4 │ delta").joinToString("\n"),
            numbered(root, "mod.txt"),
        )
    }

    @Test
    fun `a deleted file is all removals and a new one all additions`() {
        val root = seeded()
        assertEquals("- 1 │ delete me\n- 2 │ line2", numbered(root, "gone.txt"))
        assertEquals("+ 1 │ hello\n+ 2 │ new file", numbered(root, "added.txt"))
    }

    @Test
    fun `an untracked file reads its body from disk as additions`() {
        val root = seeded()
        assertEquals("+ 1 │ untracked content\n+ 2 │ second", numbered(root, "untracked.txt"))
    }

    @Test
    fun `a renamed and modified file shows the changed lines against its origin`() {
        val root = seeded()
        assertEquals(
            listOf("  1 │ rename body", "- 2 │ line2", "+ 2 │ CHANGED", "  3 │ line3").joinToString("\n"),
            numbered(root, "newname.txt"),
        )
    }

    @Test
    fun `a pure rename has no line changes to draw`() {
        val root = repo("pure-rename")
        write(root, "old.txt", "one\ntwo\nthree\n")
        commitAll(root, "base")
        git(root, "mv", "old.txt", "new.txt")
        val e = entry(root, "new.txt")
        assertEquals(GitDiff.ChangeKind.RENAMED, e.change.kind)
        assertEquals("old.txt", e.change.from)
        assertEquals(GitDiffEdge.FileDiff.Empty, GitDiffEdge.diffOf(e.workspace, e.base, e.change))
    }

    @Test
    fun `a binary file is Binary on both tracked and untracked paths`() {
        val root = repo("binary")
        val tracked = File(root, "bin.dat").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
        commitAll(root, "base")
        tracked.writeBytes(byteArrayOf(0, 9, 2, 3))
        File(root, "raw.dat").apply { writeBytes(byteArrayOf(1, 0, 5)) }
        val trackedEntry = entry(root, "bin.dat")
        assertEquals(
            GitDiffEdge.FileDiff.Binary,
            GitDiffEdge.diffOf(trackedEntry.workspace, trackedEntry.base, trackedEntry.change),
        )
        val rawEntry = entry(root, "raw.dat")
        assertEquals(
            GitDiffEdge.FileDiff.Binary,
            GitDiffEdge.diffOf(rawEntry.workspace, rawEntry.base, rawEntry.change),
        )
    }

    @Test
    fun `an unborn branch compares against the empty tree`() {
        val root = repo("unborn")
        write(root, "first.txt", "hi\n")
        git(root, "add", "first.txt")
        val e = entry(root, "first.txt")
        assertEquals(GitDiff.Base.EMPTY_TREE, e.base)
        assertEquals(GitDiff.ChangeKind.ADDED, e.change.kind)
        val diff = assertIs<GitDiffEdge.FileDiff.Numbered>(GitDiffEdge.diffOf(e.workspace, e.base, e.change))
        assertEquals("+ 1 │ hi", diff.text)
    }

    @Test
    fun `an empty untracked file has nothing to draw`() {
        val root = repo("empty-untracked")
        write(root, "blank.txt", "")
        val e = entry(root, "blank.txt")
        assertEquals(GitDiffEdge.FileDiff.Empty, GitDiffEdge.diffOf(e.workspace, e.base, e.change))
    }

    @Test
    fun `a plain directory refuses with the not-a-repo reason`() {
        val plain = File(dir, "plain").apply { mkdirs() }
        val failed = assertIs<GitDiffEdge.TreeResult.Failed>(GitDiffEdge.tree(plain.absolutePath))
        assertTrue("not a git repository" in failed.reason, failed.reason)
    }
}
