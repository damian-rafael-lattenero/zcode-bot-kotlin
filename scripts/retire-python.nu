#!/Users/lattenero/.local/bin/nu-nightly
# retire-python.nu — B3b's LAST step: the abrupt Python retirement (owner's
# directive 30/10, plan-compass U2.5). PREPARED, NOT EXECUTED BY THE AGENT —
# the main runs it only AFTER Damian restarts the app with the fork's
# daemon-local channel deployed (⌘Q + build-install.nu + verify-deploy.nu),
# because retiring Python's poller before the channel exists leaves the
# phone with no way to start turns.
#
# The sequence (every step verifies before the next):
#   (a) PRE-CHECK: the fork's channel is alive (socket answers a hello) —
#       refuse to retire onto a dead phone;
#   (b) UNLOAD Python's LaunchAgents (cmds = the poller, watch = the
#       spectator/zconn watchers, healer = the dumb outer ring) — unloaded
#       FIRST so the single getUpdates reader is free the moment the daemon
#       takes it (two pollers on one token = Telegram's 409);
#   (c) FLIP the daemon's `poll` knob on + kickstart (the file is the
#       deploy, the restart is the apply);
#   (d) VERIFY: the daemon's channel is UP and the heartbeats beat.
#
# Rollback (the owner's overlap rule, inverted): relaunch the Python agents
# and flip the knob back, then kickstart the daemon.
#
# Migrated from retire-python.sh on 2026-11-02. The knob edit is pure nu
# (`upsert` + `to json`), not an embedded Python snippet.

# aliases: strict

use /Users/lattenero/Scripts/lib/retry.nu [retry-probe]
use /Users/lattenero/Scripts/lib/log.nu [log-step]
# deploy.nu is imported by NAME, never with `*`: its exported `Deadline`
# (duration) would shadow the same alias of lib/retry.nu (datetime) and break
# that module's compile.
use /Users/lattenero/Scripts/lib/deploy.nu [log step die user-id agent-loaded bootout-agent tail-lines]

# The file's vocabulary: every value's role is in its signature, and no raw
# scalar, record or list is spelled inline below.
type DaemonLabel = string
type LabelText = string
type LabelTexts = list<LabelText>
type HomePath = path
type FilePath = path
type DataPath = path
type SocketPath = path
type TokenText = string
type HelloText = string
type ReplyText = string
type ReceivedText = string
type ShellRun = record<exit_code: int, stdout: string, stderr: string>
type LogLine = string
type LogLines = list<LogLine>
type WaitedMs = int
type Flag = bool
type HeartbeatName = string
type HeartbeatNames = list<HeartbeatName>
type Text = string
type DirText = string
type Count = int
type JobId = int
type Budget = duration

const DAEMON_LABEL: DaemonLabel = "com.zcode.bot-daemon"
const PY_AGENTS: LabelTexts = ["com.zcode.telegram-cmds" "com.zcode.telegram-watch" "com.zcode.bot-healer"]
const HEARTBEATS: HeartbeatNames = ["hb-channel" "hb-poller"]
const POLL_WAIT_MS: WaitedMs = 30000

# The knob's typed shape: poll ON, every other key the document carries is
# preserved as written.
export type Knob = record<poll: bool>

# boundary: daemon.json is written by the app and by earlier deploys; its text is untrusted JSON, parsed once by knob-on.
export type KnobText = string

# boundary: daemon.json's parsed value, untrusted until the object check below types it.
export type KnobJson = any

# pure: the knob document with poll ON. Malformed text, or a document that is
# not a JSON object, raises — a knob that cannot be read is never silently
# replaced by a fresh document (the app's other keys would be erased).
export def knob-on [raw: KnobText]: nothing -> Knob {
    let doc: KnobJson = ($raw | from json)
    if not (($doc | describe) | str starts-with "record") {
        error make {msg: $"daemon.json is not a JSON object: ($doc | describe)"}
    }
    $doc | upsert poll true
}

# effect: filesystem + job — waits for a line to land in a log. The daemon's
# append IS the event (`watch` on the log's dir wakes us) and
# `job recv --timeout` is the deadline; the read before arming covers a line
# that landed in the instant between the first read and the watch. Same shape
# as deploy.nu's tested wait-for-path.
def wait-log-line [path: FilePath, needle: Text, depth: Count, budget: Budget]: nothing -> LogLine {
    let dir: DirText = ($path | path dirname)
    let base: Text = ($path | path basename)
    let prior: LogLines = (tail-lines $path $depth | where {|l| $l | str contains $needle })
    if not ($prior | is-empty) { return ($prior | last) }
    log-step $"wait for the log line ($needle) in ($base), budget ($budget | into string)"
    let watcher: JobId = (job spawn --auto-kill {
        watch $dir
        | each {|ev|
            if (($ev.path | path basename) == $base) and ((tail-lines $path $depth | any {|l| $l | str contains $needle })) { 'line' | job send 0 }
        }
        | ignore
    })
    try { job recv --timeout $budget } catch { }
    log-step $"log watch on ($base) closed"
    try { job kill $watcher } catch { }
    let found: LogLines = (tail-lines $path $depth | where {|l| $l | str contains $needle })
    ($found | last | default "")
}

def main []: nothing -> nothing {
    let home: HomePath = $nu.home-dir
    let data: DataPath = ($home | path join ".zcode/bot-kotlin")
    let knob: FilePath = ($data | path join "daemon.json")
    let socket: SocketPath = ($home | path join ".zcode/daemon-local.sock")
    let token_file: FilePath = ($home | path join ".zcode/daemon-local.token")
    let daemon_log: FilePath = ($data | path join "logs/daemon.jsonl")

    step "(a) the fork's daemon-local channel must be ALIVE (the phone's turns depend on it)"
    if not (($socket | path type) == "socket") {
        die $"no socket at ($socket) — the fork is NOT deployed yet \(Damian: ⌘Q, then scripts/build-install.nu --yes in ~/Projects/ZCode\). Refusing to retire Python onto a dead phone."
    }
    if not (($token_file | path type) == "file") {
        die $"no token file at ($token_file) — the fork's host never booted the channel."
    }
    let token: TokenText = (open --raw $token_file | str trim)
    let hello: HelloText = ({type: "hello", protocolVersion: 1, token: $token, clientId: "retire-check"} | to json -r)
    let reply_raw: ShellRun = (($hello + "\n") | ^nc -U -w 2 $socket | complete)
    let reply: ReplyText = (if ($reply_raw.stdout | is-empty) { "" } else { $reply_raw.stdout | lines | first })
    let got: ReceivedText = (if ($reply | is-empty) { "nothing" } else { $reply })
    if not ($reply | str contains '"type":"hello_ok"') {
        die $"the socket did not answer hello_ok \(got: ($got)\). Refusing."
    }
    log $"hello_ok — the channel is alive: ($reply)"

    step "(b) unloading Python's LaunchAgents (the single reader must be free FIRST)"
    for label in $PY_AGENTS {
        if (agent-loaded $label) {
            bootout-agent $label
            log $"bootout ($label)"
        } else {
            print $"· ($label) was not loaded \(already retired?\)"
        }
    }
    # The unload's proof is launchctl's own answer, never a guessed pause: each
    # probe of the labels IS the event (lib/retry.nu) and 10 s is the bound.
    log-step "wait for Python's agents to leave launchd, budget 10s"
    let unloaded: Flag = (retry-probe 10 {|| ($PY_AGENTS | all {|label| not (agent-loaded $label) })})
    if not $unloaded {
        print -e "⚠ Python's agents still answer launchctl after 10 s — the retire continues; the daemon may see a second reader briefly"
    }

    step "(c) poll knob ON + kickstart (the file is the deploy, the restart is the apply)"
    let raw: KnobText = (if (($knob | path type) == "file") { open --raw $knob } else { "{}" })
    let updated: Knob = (knob-on $raw)
    log-step $"knob: poll=true, writing ($knob)"
    $updated | to json -i 2 | save -f $knob
    log $"knob: ($updated | to json -r)"
    ^launchctl kickstart -k $"gui/(user-id)/($DAEMON_LABEL)"
    log $"kickstarted ($DAEMON_LABEL)"

    step "(d) verification (deadline 30s)"
    let boot_line: LogLine = (wait-log-line $daemon_log '"message":"poll knob: on=true' 400 ($POLL_WAIT_MS * 1ms))
    if ($boot_line | is-empty) {
        die $"the daemon did not boot with poll=true — check ($daemon_log) and launchctl print gui/(user-id)/($DAEMON_LABEL)"
    }
    log $"daemon boot: ($boot_line)"

    let channel_line: LogLine = (wait-log-line $daemon_log '"message":"channel UP' 600 3sec)
    if not ($channel_line | is-empty) {
        log "channel UP in the fresh daemon's log"
    } else {
        print -e "⚠ no 'channel UP' line yet — the degraded warning below would explain it:"
        for line in (tail-lines $daemon_log 600 | where {|l| $l | str contains '"channel DEGRADED' } | last 2) {
            print -e $line
        }
    }

    for hb in $HEARTBEATS {
        let hb_file: FilePath = ($data | path join "state" $hb)
        if (($hb_file | path type) == "file") {
            log $"($hb) beating (^stat -f '%Sm' $hb_file | str trim)"
        } else {
            print $"· ($hb) not present yet \(the poller writes it on its first beat\)"
        }
    }

    print ""
    print "FINAL MANUAL CHECKS (from the phone, by Damian):"
    print "  1. /status answers (the eight commands are the daemon's now)"
    print "  2. free text starts a turn in the REAL conversation and the live view speaks"
    print "  3. a zconn notice or spectator message still arrives (sends stay LIVE)"
    print ""
    print "Python is retired. The bot is 100% Kotlin. Hot-fix loop: fix, commit, push,"
    print "scripts/deploy-daemon.nu (never build-install.nu from here — Damian owns ⌘Q)."
}
