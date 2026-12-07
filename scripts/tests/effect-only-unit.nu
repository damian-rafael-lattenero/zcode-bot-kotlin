#!/opt/homebrew/bin/nu
# effect-only-unit.nu — deploy-comparator.nu and deploy-daemon.nu are
# effect-only orchestration: a build, an install, launchctl bootstraps and a
# deadline wait, with no pure branch worth pinning as a value. Their behavior
# is proven end to end by deploy-fork-and-retire.nu, and daemon arming is not
# re-tested here: the wait rides the hub's wait-armed, whose law lives in
# /Users/lattenero/Scripts/tests/lib/deploy.nu (one source, not a duplicate).
# What a unit test can still prove generically is the structural contract:
# both parse, their shebang interpreter resolves on disk, no pre-hub import
# survives, and neither opts out of the alias law.
# covers: /Users/lattenero/Projects/zcode-bot-kotlin/scripts/deploy-comparator.nu
# covers: /Users/lattenero/Projects/zcode-bot-kotlin/scripts/deploy-daemon.nu
# kind: unit
# aliases: strict
use std/assert
use /Users/lattenero/Scripts/lib/structural.nu *

type RootPath = string
type ScriptNames = list<string>
type OptOuts = list<string>

const NAMES: ScriptNames = ["deploy-comparator.nu" "deploy-daemon.nu"]

# The scripts of THIS checkout (worktree or clone), never a hardcoded sibling.
let root: RootPath = ($env.FILE_PWD | path dirname | path dirname)
let files: Files = ($NAMES | each {|name| $root | path join "scripts" $name })
assert equal 2 ($files | length) "both effect-only scripts are in the pair"

# parse + shebang + stale imports: the hub's one structural proof.
let found: Findings = (findings $files)
assert equal [] $found ($found | to json)
assert equal [] ($found | where {|f| $f.reason == 'parse'}) "both scripts parse"
assert equal [] ($found | where {|f| $f.reason == 'shebang'}) "both shebang interpreters resolve on disk"
assert equal [] ($found | where {|f| $f.reason == 'stale-import'}) "no pre-hub import survives"

# the alias law is not opted out of.
let optOuts: OptOuts = ($files | where {|f| (open --raw $f) | str contains '# aliases: loose'})
assert equal [] $optOuts "neither script declares '# aliases: loose'"

print "effect-only unit: comparator + daemon structural contract green (2 scripts)"
