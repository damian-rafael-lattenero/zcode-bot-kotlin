# structural.nu — the family's proof in the law's mode B (the scripts here are
# effects: builds, launchctl, deploys, log reads). Every script must parse, its
# shebang interpreter must resolve, and no stale pre-hub import may survive.
# Semantics belong to each script's own test.
# covers: /Users/lattenero/Projects/zcode-bot-kotlin/scripts/*.nu
# kind: unit
# kind: e2e
use std/assert
use /Users/lattenero/Scripts/lib/structural.nu *

export type SourceText = string
export type Flag = bool

let files: Files = (glob '/Users/lattenero/Projects/zcode-bot-kotlin/scripts/*.nu' | where {|f| ($f | path basename) != 'test.nu'})
assert greater ($files | length) 10 "the glob must see the family"

# The unit leg is the corpus contract: every script is a main-only edge, so
# what each one owns is its shape — it parses, it exposes main, and it never
# opts out of the strict alias law.
for file in $files {
    let src: SourceText = (open --raw $file)
    let hasMain: Flag = ($src =~ '(?m)^\s*(export\s+)?def\s+main')
    assert $hasMain $"($file) must expose main"
    let loose: Flag = ($src | lines | any {|l| ($l | str trim) == '# aliases: loose'})
    assert (not $loose) $"($file) must not opt out of the strict law"
}

let found: Findings = (findings $files)
assert equal $found [] ($found | to json)

print $"bot scripts structural ok — ($files | length) scripts"
