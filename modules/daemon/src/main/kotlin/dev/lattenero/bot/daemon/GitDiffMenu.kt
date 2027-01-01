package dev.lattenero.bot.daemon

import java.util.concurrent.atomic.AtomicReference

/**
 * THE /gitdiff REGISTRY — the file buttons carry only `gd:<id>:<view>`
 * (Telegram's callback_data ceiling is 64 BYTES) and this table holds what
 * the id names: the workspace the list was read from, the revision its diff
 * compares against, and the change itself. The state is a VALUE replaced
 * whole (an immutable snapshot in one atomic reference); bounded like the
 * file viewer's registry — the oldest entry dies first, and a stale tap
 * answers the honest miss.
 */
internal class GitDiffMenu(private val cap: Int = REGISTRY_CAP) {

    /** One listable file: where, against what, and what change. */
    data class Entry(val workspace: String, val base: GitDiff.Base, val change: GitDiff.Change)

    /** The whole registry as one value: the entries in insertion order and the next id. */
    private data class State(val entries: Map<Int, Entry> = emptyMap(), val nextId: Int = 1)

    private val state = AtomicReference(State())

    /** Registers one file row and answers its id (never 0 — the wire's own truthiness). */
    fun register(workspace: String, base: GitDiff.Base, change: GitDiff.Change): Int {
        val applied = state.updateAndGet { current ->
            val added = current.entries + (current.nextId to Entry(workspace, base, change))
            State(evict(added), current.nextId + 1)
        }
        return applied.nextId - 1
    }

    /** The entry behind an id, or null when the registry never knew it (or dropped it). */
    fun get(id: Int): Entry? = state.get().entries[id]

    /** The live count — tests and the miss log read it. */
    fun size(): Int = state.get().entries.size

    private fun evict(entries: Map<Int, Entry>): Map<Int, Entry> =
        if (entries.size <= cap) {
            entries
        } else {
            entries.entries.drop(entries.size - cap).associate { it.key to it.value }
        }

    companion object {
        /** The ceiling: past this, the oldest list's entry is gone. */
        const val REGISTRY_CAP: Int = 60

        /** The command the phone types: bare or with an ignored argument. */
        const val COMMAND: String = "/gitdiff"
        const val COMMAND_PREFIX: String = "/gitdiff "

        /** The callback vocabulary: `gd:<id>:s` (side by side) or `gd:<id>:u` (unified). */
        const val PREFIX: String = "gd:"
        const val VIEW_SEP: String = ":"
        const val VIEW_SIDE: String = "s"
        const val VIEW_UNIFIED: String = "u"

        /** The honest miss a stale tap answers. */
        const val MISSED: String = "🤷 That button belongs to an older list — /gitdiff brings a fresh one."
    }
}
