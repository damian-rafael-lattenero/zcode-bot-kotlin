#!/Users/lattenero/.local/bin/nu-nightly
# install-carbon.nu — installs the carbon card's DESIGNED renderer tools:
# render.mjs + its Shiki dependency under ~/.zcode/bot-kotlin/tools/carbon.
# Chrome and node are system binaries (absolute paths — launchd's PATH is
# narrow); this script only proves they exist. The daemon falls back to the
# silicon press when the tools are missing (the boot line says which).
#
# aliases: strict

type ToolPath = string
type RepoPath = path
type ToolsPath = path
type SourcePath = path
type ToolName = string
type ChecksPath = string
type Flag = bool
type ShellRun = record<exit_code: int, stdout: string, stderr: string>
type ToolCheck = record<name: ToolName, path: ChecksPath>
export type ToolChecks = list<ToolCheck>

const NODE: ToolPath = "/opt/homebrew/bin/node"
const CHROME: ToolPath = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
const NPM: ToolPath = "/opt/homebrew/bin/npm"

def install-shiki [tools: ToolsPath]: nothing -> nothing {
    print "carbon: installing shiki (the first run needs the network)..."
    let installed: ShellRun = (do { ^$NPM install --prefix $tools --no-fund --no-audit --loglevel=error } | complete)
    if $installed.exit_code != 0 {
        print -e $installed.stderr
        error make { msg: "carbon: npm install failed — the bot will paint silicon cards" }
    }
}

# The check table as a value: node/chrome are SYSTEM binaries (absolute —
# launchd's PATH is narrow), the renderer pair lives under the tools dir.
export def tool-checks [tools: ToolsPath]: nothing -> ToolChecks {
    [
        { name: "node", path: $NODE }
        { name: "chrome", path: $CHROME }
        { name: "render.mjs", path: ($tools | path join "render.mjs" | into string) }
        { name: "shiki", path: ($tools | path join "node_modules/shiki" | into string) }
    ]
}

def main []: nothing -> nothing {
    let repo: RepoPath = ($env.FILE_PWD | path dirname)
    let tools: ToolsPath = ($nu.home-dir | path join ".zcode/bot-kotlin/tools/carbon")
    let source: SourcePath = ($repo | path join "scripts/carbon")

    mkdir $tools
    cp ($source | path join "render.mjs") $tools
    cp ($source | path join "package.json") $tools

    if not (($tools | path join "node_modules/shiki") | path exists) {
        install-shiki $tools
    }

    let checks: ToolChecks = (tool-checks $tools)
    for check in $checks {
        if not ($check.path | path exists) {
            error make { msg: $"carbon: missing ($check.name) at ($check.path)" }
        }
    }
    print $"carbon tools ready: ($tools)"
}
