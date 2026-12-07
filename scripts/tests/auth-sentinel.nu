#!/opt/homebrew/bin/nu
# auth-sentinel.nu — the sentinel's decision matrix as values: no ps, no
# network, no clock. decide() is the whole dialogs-to-Telegram contract and
# etime_to_s() is the young-process signal the asker guess rides.
# kind: unit
# aliases: strict
use std/assert
use ../auth-sentinel.nu [decide, etime_to_s, EpisodeState, Presence]

const CLOSED: EpisodeState = {open: false, pid: 0, name: "", started_s: 0, started_clock: "", notified: 0, repinged: false, dismissed: false}
const OPEN: EpisodeState = {open: true, pid: 36747, name: "SecurityAgent", started_s: 1000, started_clock: "10:21", notified: 1000, repinged: false, dismissed: false}
const DEAD: Presence = {alive: false, pid: 0, name: ""}
const LIVE: Presence = {alive: true, pid: 36747, name: "SecurityAgent"}

# The dead baseline: absence is not an episode, and an episode that ends
# resolves exactly once (the closed book is the return value).
assert equal {action: "none", quiet: true, episode: $CLOSED} (decide $CLOSED $DEAD 2000) "no dialog + no episode → none, quiet"
assert equal {action: "resolve", quiet: false, episode: $CLOSED} (decide $OPEN $DEAD 2000) "the dialog closed → resolve carries the closed episode"
assert equal "resolve" (decide $OPEN $DEAD 2000 | get action) "resolve is the action, never a silent drop"
assert equal true (decide ($OPEN | update dismissed true) $DEAD 2000 | get quiet) "a dismissed episode resolves silently (the owner already spoke)"

# A live dialog with no open episode is a fresh alert, with the episode born
# on the spot: the pid, the birth second and the received stamp are receipts.
assert equal "alert" (decide $CLOSED $LIVE 2000 | get action) "new dialog → alert"
assert equal true (decide $CLOSED $LIVE 2000 | get episode.open) "the alert opens the episode"
assert equal 36747 (decide $CLOSED $LIVE 2000 | get episode.pid) "the episode carries the dialog's pid"
assert equal 2000 (decide $CLOSED $LIVE 2000 | get episode.notified) "notified is stamped at birth"
assert equal false (decide $CLOSED $LIVE 2000 | get episode.dismissed) "a new episode is not dismissed"
assert equal 5 (decide $CLOSED $LIVE 2000 | get episode.started_clock | str length) "started_clock is a HH:MM stamp"

# Same pid: the 15-minute reping is the ONLY second signal, it fires once,
# and it keeps the original notified stamp.
assert equal "none" (decide $OPEN $LIVE 1100 | get action) "fresh episode → quiet"
assert equal "none" (decide $OPEN $LIVE (1000 + 899) | get action) "one second inside the reping window → quiet"
assert equal "reping" (decide $OPEN $LIVE (1000 + 900) | get action) "exactly REPING_AFTER_S → one reping"
assert equal true (decide $OPEN $LIVE 1900 | get episode.repinged) "the reping marks the episode"
assert equal 1000 (decide $OPEN $LIVE 1900 | get episode.notified) "the reping keeps the original notified stamp"
assert equal "none" (decide ($OPEN | update repinged true) $LIVE 5000 | get action) "the reping happens once"
assert equal "none" (decide ($OPEN | update dismissed true) $LIVE 5000 | get action) "a dismissed episode never repings"
assert equal true (decide ($OPEN | update dismissed true) $LIVE 5000 | get quiet) "a dismissed episode is quiet"

# notified == 0 (a lost field) means "now", never 1970: a state file that
# lost the stamp must not trigger an instant reping.
assert equal "none" (decide ($OPEN | update notified 0) $LIVE 5000 | get action) "notified=0 defaults to now, never an instant reping"

# A NEW pid replaces the episode: the old dialog closed and another opened.
assert equal "alert" (decide $OPEN {alive: true, pid: 99, name: "UserNotificationCenter"} 1100 | get action) "a different pid is a new episode"
assert equal 99 (decide $OPEN {alive: true, pid: 99, name: "UserNotificationCenter"} 1100 | get episode.pid) "the new episode carries the new pid"

# BSD ps elapsed time is the young-process signal; every documented shape
# parses, and the day boundary is monotonic.
assert equal 45 (etime_to_s "45") "bare seconds"
assert equal 208 (etime_to_s "3:28") "mm:ss"
assert equal 720 (etime_to_s "12:00") "twelve minutes"
assert equal 5977 (etime_to_s "01:39:37") "hh:mm:ss"
assert equal 176400 (etime_to_s "2-01:00:00") "dd-hh:mm:ss"
assert equal 864000 (etime_to_s "10-00:00:00") "ten days"
assert greater (etime_to_s "2-00:00:00") (etime_to_s "1-23:59:59") "a day boundary is monotonic"

print "auth-sentinel: 28 laws green"
