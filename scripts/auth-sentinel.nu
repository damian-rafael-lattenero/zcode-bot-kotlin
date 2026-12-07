#!/Users/lattenero/.local/bin/nu-nightly
# auth-sentinel.nu — macOS password/authorization dialogs, surfaced to Telegram.
#
# The gap (the owner's ask, 2026-11-12): when macOS raises a password dialog
# (Keychain, privileged install) nobody at the keyboard sees it — the fork
# does not know it exists and whatever caused it just waits. This sentinel
# watches the two on-demand processes that host those dialogs:
#
#   - SecurityAgent          (password / authorization / Keychain prompts)
#   - UserNotificationCenter (privileged install prompts)
#
# Both spawn on demand and exit once attended (verified live 12/11: a real
# SecurityAgent episode lived 13 s, 10:21:35 -> 10:21:48). Absence is the
# honest baseline. launchd runs this every 30 s; an episode shorter than
# that is one the owner attended in person — not ours to announce.
#
# The alert says WHAT asked and WHO probably caused it, and it NEVER asks
# for the password: secrets do not ride Telegram (a key already leaked once
# through a config; the login password will not). Recurring prompts are
# killed at the root instead (sudoers NOPASSWD lines, Keychain ACLs — the
# same cure as the fork's signing identity).
#
# The "already attended" tap lands as a marker file the daemon writes
# (state/auth-dismissed) and this loop consumes — the marker is the whole
# contract: one writer (the bot), one reader (here), pid keyed, stale
# markers discarded. SendMessage stays STATELESS (the healer's law: it
# never touches getUpdates, so it cannot fight the daemon's monopoly). No
# token or chat id here: they come from ~/.zcode/telegram-remote.json, and
# the token travels through curl's config on stdin, never argv.
#
# aliases: strict

type PathText = string
type EnvName = string
type Message = string
type Stamp = string
type Seconds = int
type EpochSeconds = int
type Pid = int
type PidText = string
type Name = string
type Names = list<Name>
type ActionText = string
type Flag = bool
type Text = string
type Lines = list<Text>
type TokenText = string
type ChatIdText = string
type CurlConfig = string
type JsonBody = string
type CaseValue = string
type Count = int
type ShellRun = record<exit_code: int, stdout: string, stderr: string>

const REPING_AFTER_S: Seconds = 900
const WATCHED: Names = ["SecurityAgent", "UserNotificationCenter"]
# processes that plausibly REQUEST an auth dialog (basename match)
const ASKERS: Names = ["sudo", "security", "installer", "osascript", "codesign", "hdiutil", "diskutil", "spctl"]

# The type aliases (the owner's 22/11 law): the shapes read once, the
# signatures spell the name.
export type Presence = record<alive: Flag, pid: Pid, name: Name>
export type EpisodeState = record<open: Flag, pid: Pid, name: Name, started_s: EpochSeconds, started_clock: Stamp, notified: EpochSeconds, repinged: Flag, dismissed: Flag>
type SentinelPlan = record<action: ActionText, quiet: Flag, episode: EpisodeState>
type SelfTestCase = record<name: Text, got: CaseValue, want: CaseValue>
type SelfTestCases = list<SelfTestCase>
type ProcessRow = record<pid: int, name: string>
type ProcessTable = table<pid: int, name: string>
type PsRow = record<pid: PidText, etime: Text, comm: Text>
type PsTable = table<pid: PidText, etime: Text, comm: Text>
type Elapsed = string
type ElapsedParts = list<Elapsed>
type SecondsParts = list<Seconds>
type DayCount = int
type TgMessage = record<chat_id: ChatIdText, text: Message>

# boundary: ~/.zcode/telegram-remote.json is untrusted JSON; read once and its fields are parsed below.
type TgJson = any

# boundary: the sentinel's own state file is JSON read from disk; parsed once into EpisodeState below.
type StateJson = any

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

def log_line [log: PathText, message: Message]: nothing -> nothing {
    let stamp: Message = (date now | format date "%Y-%m-%dT%H:%M:%S%:z")
    let parent: PathText = ($log | path dirname)
    mkdir $parent
    $"($stamp) ($message)\n" | save --append $log
}

# The dialog's host process, or the honest dead baseline.
def detect []: nothing -> Presence {
    let hits: ProcessTable = (ps | where name in $WATCHED | sort-by pid | select pid name)
    if ($hits | is-empty) { return {alive: false, pid: 0, name: ""} }
    let first: ProcessRow = ($hits | first)
    {alive: true, pid: ($first.pid | into int), name: ($first.name | into string)}
}

def closed_episode []: nothing -> EpisodeState {
    {
        open: false
        pid: 0
        name: ""
        started_s: 0
        started_clock: ""
        notified: 0
        repinged: false
        dismissed: false
    }
}

def dead_plan [episode: EpisodeState]: nothing -> SentinelPlan {
    if $episode.open {
        return {action: "resolve", quiet: $episode.dismissed, episode: (closed_episode)}
    }
    {action: "none", quiet: true, episode: $episode}
}

# THE decision, pure: every input is a value, every output is a record (the
# healer's discipline — testable from --selftest without touching ps).
#   - no dialog + open episode    -> resolve (silent when already dismissed)
#   - dialog + new pid            -> alert (a fresh episode is born)
#   - dialog + same pid, fresh    -> none (quiet)
#   - dialog + same pid, waited   -> ONE reping, then quiet
#   - dialog + same pid, dismissed-> none (quiet — the owner already spoke)
def open_plan [episode: EpisodeState, now: EpochSeconds]: nothing -> SentinelPlan {
    if $episode.dismissed {
        return {action: "none", quiet: true, episode: $episode}
    }
    let notified: EpochSeconds = if $episode.notified == 0 { $now } else { $episode.notified }
    let waited: Seconds = ($now - $notified)
    if (not $episode.repinged) and ($waited >= $REPING_AFTER_S) {
        return {action: "reping", quiet: false, episode: ($episode | update repinged true)}
    }
    {action: "none", quiet: true, episode: $episode}
}

def alert_plan [present: Presence, now: EpochSeconds]: nothing -> SentinelPlan {
    let clock: Stamp = (date now | format date "%H:%M")
    {
        action: "alert"
        quiet: false
        episode: {
            open: true
            pid: $present.pid
            name: $present.name
            started_s: $now
            started_clock: $clock
            notified: $now
            repinged: false
            dismissed: false
        }
    }
}

export def decide [episode: EpisodeState, present: Presence, now: EpochSeconds]: nothing -> SentinelPlan {
    if not $present.alive { return (dead_plan $episode) }
    if ($episode.open) and ($episode.pid == $present.pid) { return (open_plan $episode $now) }
    alert_plan $present $now
}

# BSD ps elapsed ("[[dd-]hh:]mm:ss") to seconds — the young-process signal.
export def etime_to_s [e: Elapsed]: nothing -> Seconds {
    let parts: ElapsedParts = ($e | split row "-")
    let days: DayCount = (if ($parts | length) > 1 { $parts | first | into int } else { 0 })
    let hms: SecondsParts = ($parts | last | split row ":" | each {|x| $x | into int })
    let n: Count = ($hms | length)
    let h: Count = (if $n >= 3 { $hms | first } else { 0 })
    let m: Count = (if $n >= 2 { $hms | get ($n - 2) } else { 0 })
    let s: Count = ($hms | last | default 0)
    ($days * 86400) + ($h * 3600) + ($m * 60) + $s
}

# WHO probably asked: asker-named processes always, the three youngest
# others as context — an honest guess, labeled as one, never a verdict.
def suspects []: nothing -> Message {
    let rows: Lines = (do { ^/bin/ps -axo pid,etime,comm } | complete | get stdout | lines | skip 1)
    let parsed: PsTable = ($rows | each {|l|
        $l | parse -r '^\s*(?<pid>\d+)\s+(?<etime>\S+)\s+(?<comm>\S+)' | first
    } | compact)
    if ($parsed | is-empty) { return "I could not identify the asker." }
    let named: PsTable = ($parsed | where {|r| ($r.comm | path basename) in $ASKERS })
    let young: PsTable = ($parsed | where {|r|
        ($r.comm | path basename) not-in $ASKERS and (etime_to_s $r.etime) < 120
    } | sort-by {|r| etime_to_s $r.etime } | first 3)
    let all: PsTable = ($named | append $young)
    if ($all | is-empty) { return "I could not identify the asker." }
    $all | each {|r|
        $"• ($r.comm | path basename) — pid ($r.pid), (etime_to_s $r.etime)s ago"
    } | str join "\n"
}

def alert_text [episode: EpisodeState, who: Message]: nothing -> Message {
    $"🔐 The Mac asked for a password/authorization.

Process: ($episode.name) — pid ($episode.pid) — since ($episode.started_clock).
Probable asker:
($who)

It waits on the Mac screen. The password never travels over Telegram — if it repeats, we kill it at the root."
}

def reping_text [episode: EpisodeState]: nothing -> Message {
    $"⏳ The Mac is STILL waiting for the password: ($episode.name) — pid ($episode.pid) — since ($episode.started_clock)."
}

def resolve_text [episode: EpisodeState]: nothing -> Message {
    $"🔓 The Mac password dialog closed — pid ($episode.pid), born at ($episode.started_clock)."
}

# Stateless sendMessage (the healer's siren): button_pid >= 0 attaches the
# «already attended» tap (auth:<pid>); -1 sends bare text.
def notify [text: Message, button_pid: Pid]: nothing -> nothing {
    let path: PathText = (cfg_path "AUTH_SENTINEL_TELEGRAM" "~/.zcode/telegram-remote.json")
    if not ($path | path exists) { return }
    let cfg: TgJson = (try { open --raw $path | from json } catch { return })
    let token: TokenText = ($cfg | get --optional token | default "" | into string)
    let chat: ChatIdText = ($cfg | get --optional chat_id | default "" | into string)
    if ($token | is-empty) or ($chat | is-empty) { return }
    let base: TgMessage = {chat_id: $chat, text: $text}
    let body: TgMessage = (if $button_pid >= 0 {
        $base | insert reply_markup {inline_keyboard: [[{text: "✅ Already attended", callback_data: $"auth:($button_pid)"}]]}
    } else {
        $base
    })
    # the token goes through curl's config on stdin, never argv
    let curl_cfg: CurlConfig = $"url = \"https://api.telegram.org/bot($token)/sendMessage\"\n"
    let res: ShellRun = ($curl_cfg | ^curl -fsS --max-time 8 -K - -H "Content-Type: application/json" -d ($body | to json -r) | complete)
    if $res.exit_code != 0 {
        log_line (cfg_path "AUTH_SENTINEL_LOG" "~/.zcode/bot-kotlin/logs/auth-sentinel.log") $"notify FAILED: ($res.stderr | str trim)"
    }
}

def load_episode [state: PathText]: nothing -> EpisodeState {
    if not ($state | path exists) { return (closed_episode) }
    let raw: StateJson = (try { open --raw $state | from json } catch { {} })
    {
        open: ($raw | get --optional open | default false | into bool)
        pid: ($raw | get --optional pid | default 0 | into int)
        name: ($raw | get --optional name | default "" | into string)
        started_s: ($raw | get --optional started_s | default 0 | into int)
        started_clock: ($raw | get --optional started_clock | default "" | into string)
        notified: ($raw | get --optional notified | default 0 | into int)
        repinged: ($raw | get --optional repinged | default false | into bool)
        dismissed: ($raw | get --optional dismissed | default false | into bool)
    }
}

# The bot's marker: READ here, consumed only in the act phase (status and
# dry-run stay side-effect free). It names the episode it dismisses; anything
# else is stale and dies silently.
def read_marker [marker: PathText]: nothing -> Pid {
    if not ($marker | path exists) { return (-1) }
    let raw: Text = (open --raw $marker | str trim)
    try { $raw | into int } catch { -1 }
}

def apply_marker [episode: EpisodeState, marker_pid: Pid]: nothing -> EpisodeState {
    if not ($episode.open and ($marker_pid == $episode.pid)) { return $episode }
    $episode | upsert dismissed true
}

# The pure matrix (decide) plus the elapsed parser — no ps, no network.
def selftest []: nothing -> nothing {
    let dead: Presence = {alive: false, pid: 0, name: ""}
    let live: Presence = {alive: true, pid: 36747, name: "SecurityAgent"}
    let open_e: EpisodeState = {open: true, pid: 36747, name: "SecurityAgent", started_s: 1000, started_clock: "10:21", notified: 1000, repinged: false, dismissed: false}
    let cases: SelfTestCases = [
        {name: "idle", got: (decide (closed_episode) $dead 2000 | get action | into string), want: "none"},
        {name: "resolve-open", got: (decide $open_e $dead 2000 | get action | into string), want: "resolve"},
        {name: "resolve-quiet-when-dismissed", got: (decide ($open_e | upsert dismissed true) $dead 2000 | get quiet | into string), want: "true"},
        {name: "alert-on-new", got: (decide (closed_episode) $live 2000 | get action | into string), want: "alert"},
        {name: "alert-episode-open", got: (decide (closed_episode) $live 2000 | get episode.open | into string), want: "true"},
        {name: "none-when-fresh", got: (decide $open_e $live 1100 | get action | into string), want: "none"},
        {name: "reping-after-wait", got: (decide $open_e $live (1000 + $REPING_AFTER_S) | get action | into string), want: "reping"},
        {name: "reping-once", got: (decide ($open_e | upsert repinged true) $live (1000 + $REPING_AFTER_S) | get action | into string), want: "none"},
        {name: "none-when-dismissed", got: (decide ($open_e | upsert dismissed true) $live 1100 | get action | into string), want: "none"},
        {name: "new-pid-replaces", got: (decide $open_e {alive: true, pid: 99, name: "UserNotificationCenter"} 1100 | get action | into string), want: "alert"},
        {name: "etime-seconds", got: (etime_to_s "45" | into string), want: "45"},
        {name: "etime-mmss", got: (etime_to_s "3:28" | into string), want: "208"},
        {name: "etime-hhmmss", got: (etime_to_s "01:39:37" | into string), want: "5977"},
        {name: "etime-days", got: (etime_to_s "2-01:00:00" | into string), want: "176400"},
    ]
    let fails: SelfTestCases = ($cases | where {|c| $c.got != $c.want })
    for f in $fails { print $"FAIL ($f.name): got ($f.got) want ($f.want)" }
    print $"selftest: ($cases | length) cases, ($fails | length) failures"
    if ($fails | is-not-empty) { exit 1 }
}

def main [--status, --dry-run, --selftest, --test-alert]: nothing -> nothing {
    if $selftest { selftest; return }
    let log: PathText = (cfg_path "AUTH_SENTINEL_LOG" "~/.zcode/bot-kotlin/logs/auth-sentinel.log")
    if $test_alert {
        notify "🔐 Sentinel probe — if you read this and the button answers, the channel works." 0
        log_line $log "test alert sent (callback auth:0)"
        return
    }

    let now: EpochSeconds = (now_s)
    let state: PathText = (cfg_path "AUTH_SENTINEL_STATE" "~/.zcode/bot-kotlin/state/auth-sentinel.json")
    let marker: PathText = (cfg_path "AUTH_SENTINEL_MARKER" "~/.zcode/bot-kotlin/state/auth-dismissed")
    let present: Presence = (detect)
    let episode: EpisodeState = (load_episode $state)
    let marker_pid: Pid = (read_marker $marker)
    let effective: EpisodeState = (apply_marker $episode $marker_pid)

    let plan: SentinelPlan = (decide $effective $present $now)
    if $status {
        print ({present: $present, marker_pid: $marker_pid, plan: $plan} | to json -r)
        return
    }
    if $dry_run {
        print ($plan | to json -r)
        return
    }

    if $marker_pid >= 0 { rm -f $marker }
    let e: EpisodeState = $plan.episode
    match $plan.action {
        "alert" => {
            notify (alert_text $e (suspects)) ($e.pid | into int)
            log_line $log $"ALERT pid:($e.pid) name:($e.name)"
        }
        "reping" => {
            notify (reping_text $e) ($e.pid | into int)
            log_line $log $"REPING pid:($e.pid)"
        }
        "resolve" => {
            if not $plan.quiet {
                notify (resolve_text $episode) -1
                log_line $log $"RESOLVED pid:($episode.pid | default 0)"
            }
        }
        _ => {}
    }
    # persist what should STAND: the mutating actions carry their own new
    # episode (alert/reping fields, resolve's closed book), every other
    # tick stands on the marker-applied one. Compared against what was
    # LOADED from disk — the 12/11 drill bug: comparing against effective
    # let a consumed marker's dismissal die with its tick (the on-disk
    # state stayed dismissed:false and the 15-min reping fired anyway).
    let final: EpisodeState = (if $plan.action in ["alert", "reping", "resolve"] { $plan.episode } else { $effective })
    if ($final | to json -r) != ($episode | to json -r) {
        mkdir ($state | path dirname)
        $final | to json -r | save -f $state
    }
}
