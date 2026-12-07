#!/Users/lattenero/.local/bin/nu-nightly
# bot-healer.nu — the daemon's OWN dead-man's switch.
#
# The beacon (beacon.nu → healthchecks.io) watches the MACHINE: it stays
# green while the Mac lives, even if the bot is dead. Measured 2026-11-02:
# the bot was silent 22:02:37→22:06:03 (a /deploy killed it) and nothing
# noticed — the owner did. This script closes that hole: every 60 s it
# reads the daemon's own heartbeat and, when the beat is dead, restarts
# the LaunchAgent.
#
# The three doors that keep it honest:
#
#   1. FRESHNESS, not liveness — `launchctl print` says "loaded" even for a
#      hung process. hb-channel is written by the channel client's own
#      loop, so 5 silent minutes mean the bot is not serving the phone.
#   2. HANDS OFF DURING A DEPLOY — deploy-daemon.nu writes state/deploying
#      for its whole run; the daemon is SUPPOSED to be down then. Acting
#      there would fight the deploy.
#   3. ONE ACTION PER 5 MINUTES — a heal that does not take must not become
#      a restart loop (the flood lesson). The state file is the clock.
#
# It says what it did: a line in logs/healer.log and ONE Telegram message
# (stateless sendMessage — it never touches getUpdates, so it cannot fight
# the daemon's monopoly). No token or chat id here: they come from
# ~/.zcode/telegram-remote.json, and the token travels through curl's
# config on stdin, never argv.
#
# aliases: strict

type PathText = string
type EnvName = string
type LabelText = string
type DomainText = string
type UidText = string
type Message = string
type DetailText = string
type Seconds = int
type EpochSeconds = int
type Flag = bool
type TokenText = string
type ChatIdText = string
type CurlConfig = string
type HealAction = string
type ReasonText = string
type ShellRun = record<exit_code: int, stdout: string, stderr: string>

const LABEL: LabelText = "com.zcode.bot-daemon"
const STALE_AFTER_S: Seconds = 180
const MIN_INTERVAL_S: Seconds = 300
const DEPLOY_GRACE_S: Seconds = 900

# The type aliases (the owner's 22/11 law): the shapes read once, the
# signatures spell the name.
export type HealPlan = record<act: Flag, why: ReasonText, action: HealAction, quiet: Flag>

# boundary: ~/.zcode/telegram-remote.json is untrusted JSON; read once and its fields are parsed below.
type TgJson = any

# boundary: the healer's own state file is JSON read from disk; parsed once into HealState.
type HealJson = any
type HealState = record<ts: EpochSeconds>

def expanded [p: PathText]: nothing -> PathText {
    $p | str replace --all "~" $nu.home-dir
}

def cfg_path [name: EnvName, fallback: PathText]: nothing -> PathText {
    let raw: PathText = ($env | get --optional $name | default $fallback | into string)
    expanded $raw
}

def now_s []: nothing -> EpochSeconds {
    date now | format date "%s" | into int
}

# A missing file is infinitely old: a daemon that never wrote a heartbeat
# is exactly the case this script exists for.
def file_age_s [p: PathText, now: EpochSeconds]: nothing -> Seconds {
    if not ($p | path exists) { return 999999999 }
    let m: EpochSeconds = (^/usr/bin/stat -f %m $p | str trim | into int)
    $now - $m
}

def agent_loaded [domain: DomainText, label: LabelText]: nothing -> Flag {
    let r: ShellRun = (do { ^/bin/launchctl print $"($domain)/($label)" } | complete)
    $r.exit_code == 0
}

def read_last_heal [state: PathText]: nothing -> EpochSeconds {
    if not ($state | path exists) { return 0 }
    let parsed: HealJson = (try { open --raw $state | from json } catch { {} })
    ($parsed | get --optional ts | default 0 | into int)
}

def log_line [log: PathText, message: Message]: nothing -> nothing {
    let stamp: Message = (date now | format date "%Y-%m-%dT%H:%M:%S%:z")
    let parent: PathText = ($log | path dirname)
    mkdir $parent
    $"($stamp) ($message)\n" | save --append $log
}

# THE decision, pure: every input is a value, every output is a record.
# Guard clauses by law (anti-pattern #4 — the happy path stays flat;
# these are ordered preconditions, never a dispatch chain).
# (Testable from the REPL without touching launchd.)
export def decide [
    hb_age: Seconds,
    deploy_in_flight: Flag,
    since_last_heal: Seconds,
    loaded: Flag,
    force: Flag,
]: nothing -> HealPlan {
    if (not $force) and $hb_age < $STALE_AFTER_S {
        return {act: false, why: $"fresh heartbeat: ($hb_age)s", action: "none", quiet: true}
    }
    if (not $force) and $deploy_in_flight {
        return {act: false, why: "deploy in flight — hands off", action: "none", quiet: false}
    }
    if (not $force) and $since_last_heal < $MIN_INTERVAL_S {
        return {act: false, why: $"rate-limit: ($since_last_heal)s since the last heal", action: "none", quiet: false}
    }
    let action: HealAction = if $loaded { "kickstart" } else { "bootstrap" }
    {act: true, why: $"heartbeat mute for: ($hb_age)s", action: $action, quiet: false}
}

def notify [text: Message]: nothing -> nothing {
    let path: PathText = (cfg_path "HEALER_TELEGRAM" "~/.zcode/telegram-remote.json")
    if not ($path | path exists) { return }
    let cfg: TgJson = (try { open --raw $path | from json } catch { return })
    let token: TokenText = ($cfg | get --optional token | default "" | into string)
    let chat: ChatIdText = ($cfg | get --optional chat_id | default "" | into string)
    if ($token | is-empty) or ($chat | is-empty) { return }
    # the token goes through curl's config on stdin, never argv
    let curl_cfg: CurlConfig = $"url = \"https://api.telegram.org/bot($token)/sendMessage\"\n"
    let body: Message = ({chat_id: $chat, text: $text} | to json)
    let res: ShellRun = ($curl_cfg | ^curl -fsS --max-time 8 -K - -H "Content-Type: application/json" -d $body | complete)
    if $res.exit_code != 0 {
        log_line (cfg_path "HEALER_LOG" "~/.zcode/bot-kotlin/logs/healer.log") $"notify FAILED: ($res.stderr | str trim)"
    }
}

# The skip path lives here so main stays one flat guard (no if inside if).
def report_skip [plan: HealPlan, log: PathText, dry: Flag]: nothing -> nothing {
    if not ($plan | get --optional quiet | default false) {
        log_line $log $"skip: ($plan.why)"
    }
    if $dry { print $plan.why }
}

def main [--dry-run, --force, --status]: nothing -> nothing {
    let now: EpochSeconds = (now_s)
    let hb: PathText = (cfg_path "HEALER_HB" "~/.zcode/bot-kotlin/state/hb-channel")
    let marker: PathText = (cfg_path "HEALER_DEPLOY_MARKER" "~/.zcode/bot-kotlin/state/deploying")
    let state: PathText = (cfg_path "HEALER_STATE" "~/.zcode/bot-kotlin/state/healer.json")
    let log: PathText = (cfg_path "HEALER_LOG" "~/.zcode/bot-kotlin/logs/healer.log")
    let label: LabelText = ($env | get --optional HEALER_LABEL | default $LABEL | into string)
    let daemon_plist: PathText = (cfg_path "HEALER_DAEMON_PLIST" "~/Library/LaunchAgents/com.zcode.bot-daemon.plist")
    let uid: UidText = (^/usr/bin/id -u | str trim)
    let domain: DomainText = $"gui/($uid)"

    let hb_age: Seconds = (file_age_s $hb $now)
    let marker_age: Seconds = (file_age_s $marker $now)
    let deploy_in_flight: Flag = ($marker_age < $DEPLOY_GRACE_S)
    let since_last: Seconds = ($now - (read_last_heal $state))
    let loaded: Flag = (agent_loaded $domain $label)
    let plan: HealPlan = (decide $hb_age $deploy_in_flight $since_last $loaded $force)

    if $status {
        print ({hb: $hb, hb_age_s: $hb_age, deploy_in_flight: $deploy_in_flight, loaded: $loaded, since_last_heal_s: $since_last, plan: $plan} | to json)
        return
    }
    if not $plan.act {
        report_skip $plan $log $dry_run
        return
    }
    if $dry_run {
        print ($plan | to json)
        return
    }

    let result: ShellRun = if $plan.action == "kickstart" {
        do { ^/bin/launchctl kickstart -k $"($domain)/($label)" } | complete
    } else {
        do { ^/bin/launchctl bootstrap $domain $daemon_plist } | complete
    }
    let ok: Flag = ($result.exit_code == 0)
    let detail: DetailText = if $ok { "" } else { ($result.stderr | str trim | str substring 0..200) }

    mkdir ($state | path dirname)
    {ts: $now, action: $plan.action, hb_age_s: $hb_age, ok: $ok, detail: $detail}
        | to json | save -f $state
    log_line $log $"HEAL ok=($ok) action=($plan.action) hb_age=($hb_age)s detail=($detail)"

    if $ok {
        notify $"🔧 Healer: the daemon was mute for ($hb_age / 60 | math floor) min — I raised it with ($plan.action)."
    } else {
        notify $"☠️ Healer: the daemon was mute for ($hb_age / 60 | math floor) min and I could NOT raise it with ($plan.action): ($detail). It needs hands."
    }
}
