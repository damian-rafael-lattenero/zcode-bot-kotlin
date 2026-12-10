package dev.lattenero.bot.channel

/**
 * /restart's two halves — the owner's order (10/12): a bot command that
 * restarts ZCode on the Mac, with a `--force` variant.
 *
 * - [Graceful] — `osascript` asks the app to quit. This app's quit usually
 *   only closes its window (measured by the fork deploy), so the app
 *   SURVIVING is an honest answer, never a fake success.
 * - [Force] — the measured hard half: launchd bootout (the only death
 *   without resurrection), TERM→KILL for anything left, the
 *   anti-resurrection watch, then `open -a ZCode`.
 *
 * The EFFECTS live daemon-side (the golden rule of 13/10: the channel
 * never kills its host); the command only carries the owner's word.
 */
enum class RestartMode {
    Graceful,
    Force,
}

/**
 * Pure: the /restart argument's mode. Bare = [RestartMode.Graceful];
 * `--force` (or the phone-friendly `force`) = [RestartMode.Force];
 * anything else is null — the command answers the usage line and touches
 * NOTHING (never a guess at what a stray word meant).
 */
fun restartModeOf(rest: String): RestartMode? = when (rest.trim().lowercase()) {
    "" -> RestartMode.Graceful
    "--force", "force" -> RestartMode.Force
    else -> null
}
