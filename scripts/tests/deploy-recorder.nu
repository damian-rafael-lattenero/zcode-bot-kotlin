#!/opt/homebrew/bin/nu
# deploy-recorder.nu — the day-file filter as a value: the trace listing must
# see replay-*.jsonl day files and nothing else, whatever the ls path shape.
# kind: unit
# aliases: strict
use std/assert
use ../deploy-recorder.nu [is-replay-trace]

# The day file the recorder writes, as a basename and as the full ls path.
assert equal true (is-replay-trace "replay-2026-12-06.jsonl") "a day file matches"
assert equal true (is-replay-trace "/Users/d/.zcode/bot-recordings/replay-2026-12-06.jsonl") "a full path matches by basename"
assert equal true (is-replay-trace "replay-.jsonl") "the empty stem still matches (the pattern is the contract)"

# The neighbours that must never count: another extension, a tail, the
# comparator's report.
assert equal false (is-replay-trace "replay-2026-12-06.json") "a .json write is not a day trace"
assert equal false (is-replay-trace "replay-2026-12-06.jsonl.tmp") "a temporary tail is not a day trace"
assert equal false (is-replay-trace "report-2026-12-06.jsonl") "the comparator's report is not a trace"
assert equal false (is-replay-trace "replay-2026-12-06.jsonl.gz") "a compressed trace is not a day file"

print "deploy-recorder: 7 laws green"
