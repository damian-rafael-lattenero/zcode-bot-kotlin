package dev.lattenero.bot.daemon

import dev.lattenero.bot.channel.PngRender
import dev.lattenero.bot.channel.PngShots
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The /gitdiff tap's decision table: a numbered diff registers a shot in the
 * shared 📸 registry (side by side or unified, anchored to the list message)
 * and shoots it; binary, empty, failed and unknown taps answer the honest
 * words and register nothing.
 */
class GitDiffTapsTest {

    private val said = mutableListOf<String>()
    private val shotIds = mutableListOf<Int>()
    private val shots = PngShots()
    private val menu = GitDiffMenu()
    private val change = GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "src/App.kt")

    private fun taps(
        diff: GitDiffEdge.FileDiff,
        shootError: String? = null,
        door: Boolean = true,
    ): GitDiffTaps {
        val shoot: (suspend (Int) -> String?)? = if (door) {
            { id: Int ->
                shotIds += id
                shootError
            }
        } else {
            null
        }
        return GitDiffTaps(
            menu = menu,
            shots = shots,
            diffOf = { diff },
            shoot = shoot,
            say = { text -> said += text },
        )
    }

    private fun registered(): Int = menu.register("/ws/demo", GitDiff.Base.HEAD, change)

    @Test
    fun `a side-by-side tap registers a diff shot anchored to the list message`(): Unit = runBlocking {
        val id = registered()
        taps(GitDiffEdge.FileDiff.Numbered("+ 1 │ hi")).tap("gd:$id:s", 73123)
        assertEquals(listOf(1), shotIds)
        val shot = assertNotNull(shots.get(1))
        assertEquals(PngRender.DIFF, shot.language)
        assertEquals("src/App.kt", shot.title)
        assertEquals("+ 1 │ hi", shot.text)
        assertEquals(73123L, shots.anchor(1))
        assertTrue(said.isEmpty(), "$said")
    }

    @Test
    fun `the unified view registers the unified card for the same text`(): Unit = runBlocking {
        val id = registered()
        taps(GitDiffEdge.FileDiff.Numbered("- 2 │ old\n+ 2 │ new")).tap("gd:$id:u", 55)
        val shot = assertNotNull(shots.get(1))
        assertEquals(PngRender.UNIFIED, shot.language)
        assertEquals("- 2 │ old\n+ 2 │ new", shot.text)
        assertEquals(55L, shots.anchor(1))
    }

    @Test
    fun `a shoot failure is said out loud`(): Unit = runBlocking {
        val id = registered()
        taps(GitDiffEdge.FileDiff.Numbered("+ 1 │ hi"), shootError = "📡 the upload did not fly").tap("gd:$id:s", 9)
        assertEquals(listOf("📡 the upload did not fly"), said)
    }

    @Test
    fun `an unknown id or view answers the miss and registers nothing`(): Unit = runBlocking {
        taps(GitDiffEdge.FileDiff.Numbered("+ 1 │ hi")).tap("gd:404:s", 9)
        val id = registered()
        taps(GitDiffEdge.FileDiff.Numbered("+ 1 │ hi")).tap("gd:$id:x", 9)
        assertTrue(said.any { "older list" in it }, "$said")
        assertTrue(said.any { "Unknown diff view" in it }, "$said")
        assertTrue(shotIds.isEmpty(), "$shotIds")
        assertEquals(0, shots.size())
    }

    @Test
    fun `a binary file answers its truth and draws nothing`(): Unit = runBlocking {
        val id = registered()
        taps(GitDiffEdge.FileDiff.Binary).tap("gd:$id:s", 9)
        assertTrue(said.single().contains("binary"), "$said")
        assertTrue(shotIds.isEmpty())
        assertEquals(0, shots.size())
    }

    @Test
    fun `an empty diff answers the rename or the no-changes line`(): Unit = runBlocking {
        val renamed = menu.register(
            "/ws/demo",
            GitDiff.Base.HEAD,
            GitDiff.Change(GitDiff.ChangeKind.RENAMED, "to.txt", from = "from.txt"),
        )
        taps(GitDiffEdge.FileDiff.Empty).tap("gd:$renamed:s", 9)
        assertTrue(said.any { "renamed from" in it && "from.txt" in it }, "$said")

        val plain = menu.register(
            "/ws/demo",
            GitDiff.Base.HEAD,
            GitDiff.Change(GitDiff.ChangeKind.MODIFIED, "same.txt"),
        )
        taps(GitDiffEdge.FileDiff.Empty).tap("gd:$plain:s", 9)
        assertTrue(said.any { "no line changes" in it }, "$said")
        assertEquals(0, shots.size())
    }

    @Test
    fun `a git failure answers the reason`(): Unit = runBlocking {
        val id = registered()
        taps(GitDiffEdge.FileDiff.Failed("boom from git")).tap("gd:$id:s", 9)
        assertTrue(said.single().contains("boom from git"), "$said")
        assertEquals(0, shots.size())
    }

    @Test
    fun `no image door answers honestly`(): Unit = runBlocking {
        val id = registered()
        taps(GitDiffEdge.FileDiff.Numbered("+ 1 │ hi"), door = false).tap("gd:$id:s", 9)
        assertTrue(said.single().contains("image door is off"), "$said")
        assertTrue(shotIds.isEmpty())
        assertNull(shots.get(1))
    }
}
