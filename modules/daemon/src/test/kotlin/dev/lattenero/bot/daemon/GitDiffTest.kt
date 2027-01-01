package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.Keyboards
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * /gitdiff's pure half: the porcelain v2 parse (every change kind, renames,
 * paths with spaces, an unborn branch), the list message, the file rows'
 * keyboard (both doors, the callback ceiling) and the numbered diff the
 * picture drawer reads.
 */
class GitDiffTest {

    private fun tokens(vararg rows: String): String = rows.joinToString("\u0000") + "\u0000"

    private fun rowsOf(markup: JsonObject): JsonArray = assertIs(markup["inline_keyboard"])

    private fun cell(row: JsonArray, index: Int): JsonObject = assertIs(row[index])

    private fun text(button: JsonObject): String = button["text"]?.jsonPrimitive?.content.orEmpty()

    private fun data(button: JsonObject): String = button["callback_data"]?.jsonPrimitive?.content.orEmpty()

    // ---- the porcelain parse ------------------------------------------------

    @Test
    fun `porcelain v2 parses branch and every change kind`() {
        val out = tokens(
            "# branch.oid 2324f94e4d1f2af13efd992fb3fb0ff91a07cbb3",
            "# branch.head master",
            "1 .D N... 100644 100644 000000 400f84060cfe0ddb3d899e8d33f8f303fb6e3dc1 " +
                "400f84060cfe0ddb3d899e8d33f8f303fb6e3dc1 gone.txt",
            "1 .M N... 100644 100644 100644 02b50541631ed966cb2a96d6073b203917fb7a17 " +
                "02b50541631ed966cb2a96d6073b203917fb7a17 keep.txt",
            "1 A. N... 000000 100644 100644 0000000000000000000000000000000000000000 " +
                "45b983be36b73c0788dc9cbcb76cbb80fc7bb057 added.txt",
            "2 RM N... 100644 100644 100644 faf2ce1f325981decf71fa7df761daf776ffc8b2 " +
                "faf2ce1f325981decf71fa7df761daf776ffc8b2 R100 renamed.txt",
            "ren.txt",
            "? untracked.txt",
        )
        val tree = GitDiff.parsePorcelainV2Z(out)
        assertEquals("master", tree.branch)
        assertEquals(GitDiff.Base.HEAD, tree.base)
        assertEquals(
            listOf(
                GitDiff.Change(GitDiff.ChangeKind.DELETED, "gone.txt"),
                GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "keep.txt"),
                GitDiff.Change(GitDiff.ChangeKind.ADDED, "added.txt"),
                GitDiff.Change(GitDiff.ChangeKind.RENAMED, "renamed.txt", from = "ren.txt"),
                GitDiff.Change(GitDiff.ChangeKind.UNTRACKED, "untracked.txt"),
            ),
            tree.changes,
        )
    }

    @Test
    fun `a path with spaces survives the field split`() {
        val out = tokens(
            "# branch.head main",
            "1 .M N... 100644 100644 100644 0000000000000000000000000000000000000000 " +
                "0000000000000000000000000000000000000000 my file with spaces.txt",
        )
        assertEquals("my file with spaces.txt", GitDiff.parsePorcelainV2Z(out).changes.single().path)
    }

    @Test
    fun `an unborn branch compares against the empty tree`() {
        val out = tokens(
            "# branch.oid (initial)",
            "# branch.head master",
            "1 A. N... 000000 100644 100644 0000000000000000000000000000000000000000 " +
                "45b983be36b73c0788dc9cbcb76cbb80fc7bb057 a.txt",
        )
        val tree = GitDiff.parsePorcelainV2Z(out)
        assertEquals(GitDiff.Base.EMPTY_TREE, tree.base)
        assertEquals(GitDiff.ChangeKind.ADDED, tree.changes.single().kind)
    }

    @Test
    fun `the vs-HEAD kind follows the worktree and the index`() {
        // AM = staged add then modified again: HEAD has no file, the diff is all additions → ADDED
        assertEquals(GitDiff.ChangeKind.ADDED, GitDiff.ChangeKind.ofXY('A', 'M'))
        // RM = staged rename then modified: still a RENAME
        assertEquals(GitDiff.ChangeKind.RENAMED, GitDiff.ChangeKind.ofXY('R', 'M'))
        // MD = staged modify then deleted in the worktree: the diff is the deletion
        assertEquals(GitDiff.ChangeKind.DELETED, GitDiff.ChangeKind.ofXY('M', 'D'))
        assertEquals(GitDiff.ChangeKind.CONFLICTED, GitDiff.ChangeKind.ofXY('U', 'U'))
        assertEquals(GitDiff.ChangeKind.TYPE_CHANGED, GitDiff.ChangeKind.ofXY('T', '.'))
        assertEquals(GitDiff.ChangeKind.OTHER, GitDiff.ChangeKind.ofXY('.', '.'))
    }

    @Test
    fun `a torn token is skipped, never guessed`() {
        val out = tokens("# branch.head main", "1", "?")
        val tree = GitDiff.parsePorcelainV2Z(out)
        assertTrue(tree.changes.isEmpty(), "no half-parsed change: ${tree.changes}")
        assertEquals("main", tree.branch)
    }

    // ---- the list message ---------------------------------------------------

    private fun sampleTree() = GitDiff.Tree(
        branch = "master",
        base = GitDiff.Base.HEAD,
        changes = listOf(
            GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "src/App.kt"),
            GitDiff.Change(GitDiff.ChangeKind.ADDED, "new.txt"),
            GitDiff.Change(GitDiff.ChangeKind.DELETED, "old.txt"),
            GitDiff.Change(GitDiff.ChangeKind.RENAMED, "to.txt", from = "from.txt"),
            GitDiff.Change(GitDiff.ChangeKind.UNTRACKED, "scratch.log"),
        ),
    )

    @Test
    fun `the list names the repo, the branch and every file with its letter`() {
        val text = GitDiff.renderList(sampleTree(), "/Users/dev/projects/demo")
        assertTrue("demo" in text, text)
        assertTrue("(master)" in text, text)
        assertTrue("5 file(s)" in text, text)
        assertTrue("M  src/App.kt" in text, text)
        assertTrue("A  new.txt" in text, text)
        assertTrue("D  old.txt" in text, text)
        assertTrue("R  from.txt → to.txt" in text, text)
        assertTrue("?  scratch.log" in text, text)
    }

    @Test
    fun `a clean tree says so`() {
        val text = GitDiff.renderList(GitDiff.Tree("main", GitDiff.Base.HEAD, emptyList()), "/w/demo")
        assertTrue("Working tree clean" in text, text)
        assertTrue("demo" in text, text)
    }

    @Test
    fun `a list past the cap announces its cut`() {
        val many = (1..25).map { GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "f$it.txt") }
        val text = GitDiff.renderList(GitDiff.Tree(null, GitDiff.Base.HEAD, many), "/w/demo")
        assertTrue("25 file(s)" in text, text)
        assertTrue("and 5 more" in text, text)
        assertTrue("f20.txt" in text, text)
        assertTrue("f21.txt" !in text, text)
    }

    @Test
    fun `a path with markup is escaped in the list`() {
        val tree = GitDiff.Tree(
            null,
            GitDiff.Base.HEAD,
            listOf(GitDiff.Change(GitDiff.ChangeKind.ADDED, "<b>weird</b>.txt")),
        )
        val text = GitDiff.renderList(tree, "/w/demo")
        assertTrue("&lt;b&gt;weird&lt;/b&gt;.txt" in text, text)
        assertTrue("<b>weird</b>" !in text, text)
    }

    // ---- the keyboard -------------------------------------------------------

    @Test
    fun `each file row offers both doors and every callback stays legal`() {
        val changes = listOf(
            GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "a/very/long/path/to/some/deeply/nested/File.kt"),
            GitDiff.Change(GitDiff.ChangeKind.DELETED, "gone.txt"),
        )
        val markup = assertNotNull(GitDiff.keyboard(changes, listOf(7, 8)))
        val rows = rowsOf(markup)
        assertEquals(2, rows.size)
        val first = assertIs<JsonArray>(rows[0])
        assertEquals(2, first.size, "one row: side by side + unified")
        val sideLabel = text(cell(first, 0))
        assertTrue(sideLabel.startsWith(Keyboards.PNG_SIDE_LABEL + " · M "), sideLabel)
        assertTrue("File.kt" in sideLabel, sideLabel)
        assertEquals("gd:7:s", data(cell(first, 0)))
        assertEquals(Keyboards.PNG_UNIFIED_LABEL, text(cell(first, 1)))
        assertEquals("gd:7:u", data(cell(first, 1)))
        val second = assertIs<JsonArray>(rows[1])
        assertEquals("gd:8:s", data(cell(second, 0)))
        assertEquals("gd:8:u", data(cell(second, 1)))
        rows.forEach { row ->
            assertIs<JsonArray>(row).forEach { button ->
                assertTrue(Keyboards.callbackDataValid(data(assertIs(button))), data(assertIs(button)))
            }
        }
    }

    @Test
    fun `a long path keeps its basename in the button label`() {
        val change = GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "a/very/long/path/to/some/deeply/nested/File.kt")
        val markup = assertNotNull(GitDiff.keyboard(listOf(change), listOf(1)))
        val label = text(cell(assertIs<JsonArray>(rowsOf(markup)[0]), 0))
        assertTrue("File.kt" in label, label)
        assertTrue(label.length <= 60, "the label caps: $label")
    }

    @Test
    fun `no rows means no keyboard`() {
        assertNull(GitDiff.keyboard(emptyList(), emptyList()))
    }

    // ---- the numbered diff ----------------------------------------------------

    @Test
    fun `numbered diff parses hunks into real old and new line numbers`() {
        val patch = listOf(
            "diff --git a/app.kt b/app.kt",
            "index 85c3040..3cc64f7 100644",
            "--- a/app.kt",
            "+++ b/app.kt",
            "@@ -1,3 +1,4 @@",
            " alpha",
            "-beta",
            "+BETA",
            " gamma",
            "+delta",
            "\\ No newline at end of file",
        ).joinToString("\n")
        assertEquals(
            listOf("  1 │ alpha", "- 2 │ beta", "+ 2 │ BETA", "  3 │ gamma", "+ 4 │ delta").joinToString("\n"),
            GitDiff.numberedDiff(patch),
        )
    }

    @Test
    fun `two hunks keep counting from their own headers`() {
        val patch = "@@ -10,2 +10,2 @@\n same\n-old\n+new\n@@ -40,1 +40,2 @@\n keep\n+plus"
        assertEquals(
            listOf("  10 │ same", "- 11 │ old", "+ 11 │ new", "  40 │ keep", "+ 41 │ plus").joinToString("\n"),
            GitDiff.numberedDiff(patch),
        )
    }

    @Test
    fun `a deleted file numbers every removed line and a new file every addition`() {
        assertEquals("- 1 │ one\n- 2 │ two", GitDiff.numberedDiff("@@ -1,2 +0,0 @@\n-one\n-two"))
        assertEquals("+ 1 │ one\n+ 2 │ two", GitDiff.addedNumbered("one\ntwo\n"))
        assertEquals("", GitDiff.addedNumbered(""))
    }

    @Test
    fun `binary patches are detected and never numbered`() {
        assertTrue(GitDiff.isBinary("diff --git a/bin b/bin\nBinary files a/bin and b/bin differ\n"))
        assertTrue(GitDiff.isBinary("GIT binary patch\n"))
        assertTrue(!GitDiff.isBinary("@@ -1 +1 @@\n-a\n+b"))
        assertEquals("", GitDiff.numberedDiff("diff --git a/bin b/bin\nBinary files a/bin and b/bin differ\n"))
    }

    @Test
    fun `the line cap keeps the head and announces what stayed behind`() {
        val text = (1..10).joinToString("\n") { "+ $it │ line$it" }
        val capped = GitDiff.capLines(text, maxLines = 4)
        assertTrue("+ 4 │ line4" in capped, capped)
        assertTrue("+ 5 │ line5" !in capped, capped)
        assertTrue("6 more lines" in capped, capped)
        assertEquals(text, GitDiff.capLines(text, maxLines = 10))
    }
}
