package dev.lattenero.bot.daemon

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The /gitdiff registry: fresh ids, the whole entry back, the oldest dropped
 * past the cap, and the honest miss for an id the registry never knew.
 */
class GitDiffMenuTest {

    private fun change(path: String) = GitDiff.Change(GitDiff.ChangeKind.MODIFIED, path)

    @Test
    fun `register answers fresh ids and get returns the whole entry`() {
        val menu = GitDiffMenu()
        val a = menu.register("/w/demo", GitDiff.Base.HEAD, change("a.kt"))
        val b = menu.register("/w/demo", GitDiff.Base.EMPTY_TREE, change("b.kt"))
        assertTrue(a != b, "every row owns its id")
        val entry = menu.get(b)
        assertEquals("/w/demo", entry?.workspace)
        assertEquals(GitDiff.Base.EMPTY_TREE, entry?.base)
        assertEquals("b.kt", entry?.change?.path)
        assertEquals(2, menu.size())
    }

    @Test
    fun `the cap drops the oldest entry first`() {
        val menu = GitDiffMenu(cap = 2)
        val first = menu.register("/w/demo", GitDiff.Base.HEAD, change("one.kt"))
        menu.register("/w/demo", GitDiff.Base.HEAD, change("two.kt"))
        menu.register("/w/demo", GitDiff.Base.HEAD, change("three.kt"))
        assertEquals(2, menu.size(), "the registry stays bounded")
        assertNull(menu.get(first), "the oldest entry is gone")
    }

    @Test
    fun `an unknown id is the honest miss`() {
        val menu = GitDiffMenu()
        assertNull(menu.get(404))
        assertEquals(0, menu.size())
        assertTrue("gitdiff" in GitDiffMenu.MISSED, GitDiffMenu.MISSED)
    }

    @Test
    fun `the callback vocabulary stays under the 64-byte ceiling`() {
        val data = GitDiffMenu.PREFIX + 12345 + GitDiffMenu.VIEW_SEP + GitDiffMenu.VIEW_UNIFIED
        assertTrue(data.toByteArray().size <= 64, data)
        assertTrue(data.none { it.isWhitespace() }, data)
    }
}
