#!/opt/homebrew/bin/nu
# bot-healer.nu — the three doors (freshness, deploy hands-off, one action
# per 5 min) and --force, as one pure decision: no launchd, no clock.
# kind: unit
# aliases: strict
use std/assert
use ../bot-healer.nu [decide]

# Door 1 — freshness. 179 s is still serving; 180 s is 60 silent cycles and
# the healer may act (with the other doors open).
assert equal {act: false, why: "fresh heartbeat: 0s", action: "none", quiet: true} (decide 0 false 0 true false) "a beating daemon is quiet"
assert equal false (decide 179 false 300 true false | get act) "one second inside the window → no action"
assert equal "fresh heartbeat: 179s" (decide 179 false 300 true false | get why) "the reason names the measured age"
assert equal true (decide 180 false 300 true false | get act) "STALE_AFTER_S itself is stale"
assert equal "heartbeat mute for: 180s" (decide 180 false 300 true false | get why) "the act says why"

# Door 2 — a deploy owns the daemon: hands off, and NOT quiet (the skip is
# said). It outranks the rate limit but never outranks --force.
assert equal {act: false, why: "deploy in flight — hands off", action: "none", quiet: false} (decide 500 true 0 true false) "deploy in flight → hands off"
assert equal false (decide 500 true 0 true false | get quiet) "the hands-off skip is spoken"

# Door 3 — one action per MIN_INTERVAL_S; 299 s waits, 300 s acts.
assert equal false (decide 500 false 299 true false | get act) "inside the rate limit → no action"
assert equal "rate-limit: 299s since the last heal" (decide 500 false 299 true false | get why) "the reason names the wait"
assert equal true (decide 500 false 300 true false | get act) "at the rate limit → act"

# The ordered guards: a stale beat inside the rate limit is still a skip,
# and the deploy door is evaluated before the rate limit.
assert equal "rate-limit: 0s since the last heal" (decide 180 false 0 true false | get why) "stale but rate-limited → rate-limit"
assert equal "deploy in flight — hands off" (decide 500 true 0 true false | get why) "deploy outranks rate-limit"

# The action is the loaded state's: loaded → kickstart, absent → bootstrap.
assert equal "kickstart" (decide 500 false 300 true false | get action) "a loaded agent is kickstarted"
assert equal "bootstrap" (decide 500 false 300 false false | get action) "an absent agent is bootstrapped"
assert equal "none" (decide 500 true 0 true false | get action) "a skip has no action"

# --force is the drill: it bypasses all three doors and still picks the
# honest action for the loaded state.
assert equal {act: true, why: "heartbeat mute for: 0s", action: "bootstrap", quiet: false} (decide 0 true 0 false true) "force overrides freshness, deploy and rate"
assert equal true (decide 5 false 0 true true | get act) "force on a fresh beat acts"
assert equal "kickstart" (decide 10 true 0 true true | get action) "force still kickstarts a loaded agent"

print "bot-healer: 17 laws green"
