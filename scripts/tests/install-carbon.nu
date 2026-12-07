#!/opt/homebrew/bin/nu
# install-carbon.nu — the tool table as a value: node/chrome are absolute
# SYSTEM binaries (launchd's PATH is narrow), the renderer pair lives under
# the tools dir, and the four names are the whole contract.
# kind: unit
# aliases: strict
use std/assert
use ../install-carbon.nu [tool-checks, ToolChecks]

type ToolsPath = string
type PathText = string
type Names = list<string>

const TOOLS: ToolsPath = "/tmp/carbon-probe/tools"
const CHROME: PathText = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"

let checks: ToolChecks = (tool-checks $TOOLS)

assert equal 4 ($checks | length) "exactly four checks"
assert equal ["node" "chrome" "render.mjs" "shiki"] ($checks | get name) "the names are the contract, in order"
assert equal "/opt/homebrew/bin/node" ($checks | where name == "node" | get 0.path) "node is the absolute homebrew binary"
assert equal $CHROME ($checks | where name == "chrome" | get 0.path) "chrome is the absolute app binary"
assert equal "/tmp/carbon-probe/tools/render.mjs" ($checks | where name == "render.mjs" | get 0.path) "the renderer lands under the tools dir"
assert equal "/tmp/carbon-probe/tools/node_modules/shiki" ($checks | where name == "shiki" | get 0.path) "shiki lands under the tools dir"

# The table is a value of the tools dir: another base moves only the repo
# artifacts, never the system binaries.
assert equal "/opt/homebrew/bin/node" ((tool-checks "/other/tools") | where name == "node" | get 0.path) "the system binaries ignore the tools dir"
assert equal "/other/tools/render.mjs" ((tool-checks "/other/tools") | where name == "render.mjs" | get 0.path) "the renderer follows the tools dir"

# launchd's PATH is narrow: every check path must be absolute.
let relative: Names = ($checks | where {|c| not ($c.path | str starts-with "/")} | get name)
assert equal [] $relative "every check path is absolute"

print "install-carbon: 9 laws green"
