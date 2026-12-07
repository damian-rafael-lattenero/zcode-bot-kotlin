#!/opt/homebrew/bin/nu
# retire-python.nu — the retirement's only pure logic: the poll knob upsert
# over daemon.json (knob-on). Pinned: set (absent → on), replace (off → on,
# on → on), every other key preserved, and malformed input — invalid JSON or
# a document that is not an object — raises instead of silently writing a
# fresh document over the app's keys. The socket, launchctl and log reads are
# edges and belong to the e2e retirement run, not here.
# covers: /Users/lattenero/Projects/zcode-bot-kotlin/scripts/retire-python.nu
# kind: unit
# aliases: strict
use std/assert
use ../retire-python.nu [knob-on]

type JsonText = string
type Raised = string

# set: the knob did not exist, the upsert creates it ON.
assert equal {poll: true} (knob-on '{}') "an absent knob becomes poll=true"

# replace: OFF flips to ON; ON is idempotent.
assert equal {poll: true} (knob-on '{"poll": false}') "poll=false flips to true"
assert equal {poll: true} (knob-on '{"poll": true}') "poll=true stays true"

# the app's other keys are preserved exactly as written.
assert equal {poll: true, channel: "up", retries: 3} (knob-on '{"poll": false, "channel": "up", "retries": 3}') "every other key survives the upsert"
assert equal {poll: true} (knob-on '  {}  ') "surrounding whitespace is not a document"

# malformed: never a silent fresh document.
assert equal "raised" (try { knob-on '{"poll": ' } catch { "raised" }) "truncated JSON raises"
assert equal "raised" (try { knob-on 'not json' } catch { "raised" }) "non-JSON text raises"

# parse, don't validate: only a JSON OBJECT is a knob document.
assert equal "raised" (try { knob-on '[]' } catch { "raised" }) "a JSON array is not a knob document"
assert equal "raised" (try { knob-on '"just a string"' } catch { "raised" }) "a JSON string is not a knob document"
assert equal "raised" (try { knob-on '42' } catch { "raised" }) "a JSON number is not a knob document"

print "retire-python: 10 knob laws green"
