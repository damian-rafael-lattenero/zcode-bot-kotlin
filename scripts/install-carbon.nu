#!/Users/lattenero/.local/bin/nu-nightly
# install-carbon.nu — installs the carbon card's DESIGNED renderer tools:
# render.mjs + its Shiki dependency under ~/.zcode/bot-kotlin/tools/carbon.
# Chrome and node are system binaries (absolute paths — launchd's PATH is
# narrow); this script only proves they exist. The daemon falls back to the
# silicon press when the tools are missing (the boot line says which).

const NODE: string = "/opt/homebrew/bin/node"
const CHROME: string = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
const NPM: string = "/opt/homebrew/bin/npm"

def main []: nothing -> nothing {
    let repo: path = ($env.FILE_PWD | path dirname)
    let tools: path = ($nu.home-dir | path join ".zcode/bot-kotlin/tools/carbon")
    let source: path = ($repo | path join "scripts/carbon")

    mkdir $tools
    cp ($source | path join "render.mjs") $tools
    cp ($source | path join "package.json") $tools

    if not (($tools | path join "node_modules/shiki") | path exists) {
        print "carbon: installing shiki (the first run needs the network)..."
        let installed: record = (do { ^$NPM install --prefix $tools --no-fund --no-audit --loglevel=error } | complete)
        if $installed.exit_code != 0 {
            print -e $installed.stderr
            error make { msg: "carbon: npm install failed — the bot will paint silicon cards" }
        }
    }

    let checks: list<record<name: string, path: string>> = [
        { name: "node", path: $NODE }
        { name: "chrome", path: $CHROME }
        { name: "render.mjs", path: ($tools | path join "render.mjs" | into string) }
        { name: "shiki", path: ($tools | path join "node_modules/shiki" | into string) }
    ]
    for check in $checks {
        if not ($check.path | path exists) {
            error make { msg: $"carbon: missing ($check.name) at ($check.path)" }
        }
    }
    print $"carbon tools ready: ($tools)"
}
