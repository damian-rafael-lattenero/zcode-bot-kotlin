#!/opt/homebrew/bin/nu
# beacon.nu — /fail is the phone's honest signal, and an absent cursor must
# reach it. The script's two pure values, against no clock and no wire.
# kind: unit
# aliases: strict
use std/assert
use ../beacon.nu [heartbeat-target, file_age_s]
use ../lib/beacon-decision.nu [decide_down]

type Url = string
type Epoch = int
type Flag = bool
type Reason = string
type DownPlan = record<down: Flag, reason: Reason>

const UP_URL: Url = "https://hc-ping.com/abc-123"
const ABSENT: Url = "/nonexistent/beacon-probe/tg-offset"

# The target is the whole signal: healthy pings the check, a deaf poller
# pings its /fail door — appended, never invented, never on the healthy path.
assert equal $UP_URL (heartbeat-target $UP_URL false) "healthy → the plain check URL"
assert equal $"($UP_URL)/fail" (heartbeat-target $UP_URL true) "/fail is appended to the configured URL"
assert equal true ((heartbeat-target $UP_URL true) | str ends-with "/fail") "the down ping IS the /fail signal"
assert equal true ((heartbeat-target $UP_URL true) | str starts-with $UP_URL) "the /fail target keeps the secret URL's path"
assert equal false ((heartbeat-target $UP_URL false) | str contains "/fail") "a healthy ping never carries /fail"
assert equal "https://hc-ping.com/x/fail" (heartbeat-target "https://hc-ping.com/x" true) "a literal base, a literal suffix"

# An absent cursor is infinitely old — the bot never heard the phone — and
# the sentinel does not depend on `now` (the beacon's whole honesty).
assert equal 999999999 (file_age_s $ABSENT 1000) "absent → the infinite sentinel"
assert equal 999999999 (file_age_s $ABSENT 0) "absent is now-independent"

# The seal: the measured absence reaches the lib's own decision as DOWN.
let verdict: DownPlan = (decide_down (file_age_s $ABSENT 1000) false)
assert equal true $verdict.down "an absent cursor is DOWN by the lib's decision"
assert equal "poller silent 999999999s" $verdict.reason "the reason names the measured silence"

print "beacon: 10 laws green"
