package dev.lattenero.bot.channel

import kap.Behavior

/**
 * The atomic read-modify-write-with-a-result over kap's RELEASED 5.8.0 API.
 *
 * `Behavior.modify` (read-modify-write returning the transform's result) exists only in
 * unreleased kap; `getAndUpdate` is the released primitive with the same atomicity: it
 * installs the transform's next state and returns the state it REPLACED. Re-running the
 * same pure decision over that replaced state yields exactly the result the winning
 * transform produced — `Behavior`'s transform contract already requires purity and allows
 * retries under contention, so a second evaluation is lawful and cheap.
 *
 * No mutable capture, no extra lock, no dependency on an unreleased artifact. Every
 * decision in the bots keeps its pure `(State) -> Pair<State, Result>` core; this is the
 * one step that makes it atomic.
 */
inline fun <A, B> Behavior<A>.decide(crossinline decision: (A) -> Pair<A, B>): B {
    val before = getAndUpdate { state -> decision(state).first }
    return decision(before).second
}
