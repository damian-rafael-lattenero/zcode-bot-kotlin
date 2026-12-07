#!/opt/homebrew/bin/nu
# security-drill.nu — the drill's pure verdicts as values: the token near-miss
# (mcp-mutate), the handshake verdict (auth-verdict), the owner-only file modes
# (owner-only?, loose-mode, private-trio?) and the secrets conjunction
# (secrets-clean). The vectors that touch the socket, curl, lsof or gradle are
# effects; the drill's e2e run is their receipt.
# covers: /Users/lattenero/Projects/zcode-bot-kotlin/scripts/security-drill.nu
# kind: unit
# aliases: strict
use std/assert
use ../security-drill.nu [auth-verdict, loose-mode, mcp-mutate, owner-only?, private-trio?, secrets-clean]
use ../security-drill.nu [SecretCounts]

type Mode = string
type TokenText = string
type ProbeText = string
type RuleCount = int

const TOKEN: TokenText = "0123456789abcdefghijklmnopqrstuvwxyzABCD"

# mcp-mutate — one character, the right one, never the rest.
assert equal 40 ($TOKEN | str length) "the sample token is 40 characters"
let first: TokenText = (mcp-mutate $TOKEN "first")
let last: TokenText = (mcp-mutate $TOKEN "last")
assert equal "1123456789abcdefghijklmnopqrstuvwxyzABCD" $first "the first character flips 0 → 1"
assert equal "0123456789abcdefghijklmnopqrstuvwxyzABC0" $last "the last character flips D → 0"
assert equal 40 ($first | str length) "the near miss keeps the length"
assert equal ($TOKEN | str substring 1..) ($first | str substring 1..) "only the first character changes"
assert equal ($TOKEN | str substring 0..38) ($last | str substring 0..38) "only the last character changes"
assert equal "1" (mcp-mutate "0" "first") "a one-character token still flips"
assert equal "0" (mcp-mutate "a" "first") "any non-zero character becomes 0"
assert equal "0" (mcp-mutate "a" "last") "the last arm is symmetric"

# auth-verdict — hello_ok on an unauthenticated probe is the one catastrophe;
# silence without auth_failed is unexpected, never a pass.
assert equal "PASS" (auth-verdict '{"type":"auth_failed"}' 'not-a-frame' | get verdict) "auth_failed on the wrong token passes"
assert equal "FAIL" (auth-verdict '{"type":"hello_ok"}' 'junk' | get verdict) "hello_ok on the wrong token fails"
assert equal "FAIL" (auth-verdict '{"type":"auth_failed"}' '{"type":"hello_ok"}' | get verdict) "hello_ok on the garbage line fails"
assert equal "FAIL" (auth-verdict '' '' | get verdict) "silence without auth_failed is unexpected"
assert equal "V6" (auth-verdict '{"type":"auth_failed"}' '' | get id) "the verdict keeps its vector id"
assert equal "the socket answered hello_ok to an unauthenticated client!" (auth-verdict '{"type":"hello_ok"}' '' | get detail) "the hello_ok failure speaks the catastrophe"

# owner-only? — 600 or 400, nothing else.
assert equal true (owner-only? "600") "600 is owner-only"
assert equal true (owner-only? "400") "400 is owner-only"
assert equal false (owner-only? "644") "644 is not owner-only"
assert equal false (owner-only? "700") "a directory mode is not a secret file mode"
assert equal false (owner-only? "") "an absent mode is not owner-only"

# loose-mode — present and not owner-only.
assert equal false (loose-mode "600") "600 is not loose"
assert equal false (loose-mode "400") "400 is not loose"
assert equal false (loose-mode "") "an absent file is missing, never loose"
assert equal true (loose-mode "644") "644 is loose"
assert equal true (loose-mode "700") "700 on a file is loose"

# private-trio? — V5's directory/socket/token triple.
assert equal true (private-trio? "700" "600" "600") "700/600/600 is the expected trio"
assert equal false (private-trio? "755" "600" "600") "a world-traversable directory fails"
assert equal false (private-trio? "700" "644" "600") "a group-readable socket fails"
assert equal false (private-trio? "700" "600" "640") "a group-readable token fails"
assert equal false (private-trio? "" "" "") "three absences fail"

# secrets-clean — the conjunction: every count at zero and the tracked sweep
# clean. One dirty leg is enough.
let clean: SecretCounts = {trackedClean: true, historyHits: 0, trackedConfigs: 0, logsWithToken: 0, logsShaped: 0, hbInLogs: 0}
assert equal true (secrets-clean $clean) "an all-zero sweep is clean"
assert equal false (secrets-clean ($clean | update trackedClean false)) "a token in the tracked files fails the sweep"
assert equal false (secrets-clean ($clean | update historyHits 1)) "a token in history fails the sweep"
assert equal false (secrets-clean ($clean | update trackedConfigs 1)) "a tracked secret config fails the sweep"
assert equal false (secrets-clean ($clean | update logsWithToken 1)) "the real token in a log fails the sweep"
assert equal false (secrets-clean ($clean | update logsShaped 1)) "a token-shaped string in a log fails the sweep"
assert equal false (secrets-clean ($clean | update hbInLogs 1)) "a heartbeat URL in a log fails the sweep"

print "security-drill: 38 pure laws green"
