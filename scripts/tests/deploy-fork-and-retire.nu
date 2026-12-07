#!/opt/homebrew/bin/nu
# deploy-fork-and-retire.nu — the report monoid, the note fallback and the
# plist's RunAtLoad parser: the cutover's state and its one kill-switch.
# kind: unit
# aliases: strict
use std/assert
use ../deploy-fork-and-retire.nu [rpt, note-or-log, plist-autorun-text, RunState]

const STATE: RunState = {
    mode: "dryrun"
    retire: "skip"
    quit_done: false
    retire_result: "pending"
    report: ""
    exit_code: 0
    log_path: "/tmp/deploy-fork-and-retire-test.log"
    repo: "/repo"
    fork_dir: "/fork"
    sock: "/sock"
    token_file: "/token"
    tg_cfg: "/cfg"
    retire_script: "/retire.nu"
    drytag: ""
}

# rpt is the report monoid: empty appends nothing, and every later note joins
# with ONE separator in order. It mutates nothing else in the state.
assert equal "a" (rpt $STATE "a" | get report) "the first note replaces the empty report"
assert equal ($STATE | reject report) (rpt $STATE "a" | reject report) "rpt touches only the report"
assert equal "a · b" (rpt (rpt $STATE "a") "b" | get report) "the second note joins with the separator"
assert equal "a · b · c" (rpt (rpt (rpt $STATE "a") "b") "c" | get report) "order is preserved"
assert equal 3 (rpt (rpt (rpt $STATE "a") "b") "c" | get report | split row " · " | length) "exactly one separator per join"
assert equal 0 (rpt $STATE "a" | get exit_code) "rpt never touches the exit code"

# note-or-log is the failure voice's fallback: a silent phase still says
# where to look; a real note passes through verbatim.
assert equal "check the log" (note-or-log "") "an empty note becomes the log pointer"
assert equal "git fetch failed (network?)" (note-or-log "git fetch failed (network?)") "a real note is verbatim"

# The plist parser: only the exact <key>RunAtLoad</key> LINE counts (the
# repo's comment also says RunAtLoad), and <true/> may sit on the same line
# or the next one.
assert equal true (plist-autorun-text "<key>RunAtLoad</key>\n<true/>") "the key then the value on the next line"
assert equal true (plist-autorun-text "<key>RunAtLoad</key> <true/>") "the value on the same line"
assert equal true (plist-autorun-text "  <key>RunAtLoad</key>\n  <true/>") "indented XML parses"
assert equal false (plist-autorun-text "<key>RunAtLoad</key>\n<false/>") "an explicit false is not armed"
assert equal false (plist-autorun-text "<key>RunAtLoad</key>") "a key with no value is not armed"
assert equal false (plist-autorun-text "<!-- RunAtLoad -->\n<true/>") "a comment naming the key does not count"
assert equal false (plist-autorun-text "") "empty text is not armed"
assert equal false (plist-autorun-text "<key>KeepAlive</key>\n<true/>") "another key's true never arms RunAtLoad"

print "deploy-fork-and-retire: 14 laws green"
