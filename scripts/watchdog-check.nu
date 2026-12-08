#!/opt/homebrew/bin/nu
#
# SECONDARY / MANUAL diagnostic. The primary dead man's switch is the
# hosted heartbeat (healthchecks.io): the Mac's beacon pings it every
# 60 s, and the service sends the Telegram alert when the pings stop.
# This script is kept for circuit tests and for reading the diagnostic
# gist on demand. It is no longer scheduled: GitHub's cron degraded to
# one run every 3-6 h, and the workflow was retired with the old
# zcode-watchdog repo. Runbook: docs/beacon-runbook.md.
#
# Usage (manual):
#   nu scripts/watchdog-check.nu --simulate-stale-minutes 20   # circuit test
#   nu scripts/watchdog-check.nu --loop-seconds 240            # gist watch
# (token/chat read from ~/.zcode/telegram-remote.json — never env, never argv)
#
# It talks to Telegram DIRECTLY via sendMessage — stateless, it never
# fights the Mac's getUpdates monopoly (bot ADR-001). Stable-Nushell
# compatible on purpose: it does not need the nightly build.
#
# aliases: strict

# The logging law's one primitive: every step logs, and no gap runs silent.
use /Users/lattenero/Scripts/lib/log.nu [log-step]

type Text = string
type Flag = bool
type EpochSeconds = int
type Seconds = int
type Minutes = int
type ClockInt = int
type GistId = string
type UrlText = string
type PathText = string
type Message = string
type TokenText = string
type ChatIdText = string
type PayloadText = string
type CurlConfig = string
type BackoffSeconds = int
type AttemptCount = int
type BeaconStamp = string
type ShellRun = record<exit_code: int, stdout: string, stderr: string>
type SendStep = record<delivered: Flag, error: Message, wait_s: Seconds>
type SendOutcome = record<kind: string, resp: ShellRun, error: Message>
type LoopFlags = record<alerted_dead: Flag, warned_poll: Flag, undelivered: Flag>
type SendTally = record<delivered: Flag, last_error: Message>
type Ticker = record<flags: LoopFlags, first: Flag>
type GapSeconds = list<Seconds>
type JobId = int

const GIST_ID: GistId = "d61ac1dd354d8d69579a2df683db1688"
const GIST_RAW: UrlText = "https://gist.githubusercontent.com/damian-rafael-lattenero/d61ac1dd354d8d69579a2df683db1688/raw/beacon.json"
const TELEGRAM_CFG: PathText = "~/.zcode/telegram-remote.json"
const STALE_AFTER_S: Seconds = 150
const POLL_EVERY_S: Seconds = 30
const BACKOFF_S: BackoffSeconds = 5
const MAX_RETRIES: AttemptCount = 3

# boundary: the Telegram remote config is untrusted JSON; read once and its fields are parsed below.
type TgJson = any

# boundary: Telegram's reply to sendMessage is untrusted JSON; parsed once per attempt below.
type TgAnswer = any

# boundary: the diagnostic gist is untrusted JSON; parsed once per tick below.
type GistBeacon = any

def now_epoch []: nothing -> EpochSeconds {
    date now | format date "%s" | into int
}

# One attempt's verdict, as a value: did it deliver, what failed, how long
# to wait. The loop applies it; no branch nests inside another.
export def response_step [resp: TgAnswer]: nothing -> SendStep {
    if ($resp.ok? == true) {
        return {delivered: true, error: '', wait_s: 0}
    }
    let err: Message = $"Telegram API code=($resp.error_code? | default '?') desc=($resp.description? | default 'unknown')"
    if ($resp.error_code? == 429) {
        print "send: flood control (429), waiting 10s before retry"
        return {delivered: false, error: $err, wait_s: 10}
    }
    {delivered: false, error: $err, wait_s: $BACKOFF_S}
}

def attempt_step [outcome: SendOutcome]: nothing -> SendStep {
    if ($outcome.kind != 'response') {
        return {delivered: false, error: $"network error: ($outcome.error)", wait_s: $BACKOFF_S}
    }
    let res: ShellRun = $outcome.resp
    let resp: TgAnswer = (try { $res.stdout | from json } catch { {} })
    response_step $resp
}

def send [text: Message]: nothing -> Flag {
    # Missing config is a broken setup, not a transient failure: say it
    # clearly and return false so the caller can decide what to do.
    # Token/chat come from the shared config file; the token NEVER rides
    # argv or env — curl reads the URL from its config on stdin (the
    # beacon pattern; fleet audit 17/11: credentials off argv).
    let cfgPath: PathText = ($TELEGRAM_CFG | path expand | into string)
    if not ($cfgPath | path exists) {
        print $"send ERROR: no telegram config at ($cfgPath)"
        return false
    }
    let cfg: TgJson = (try { open --raw $cfgPath | from json } catch { null })
    if $cfg == null {
        print "send ERROR: telegram config is not valid JSON"
        return false
    }
    let chat: ChatIdText = ($cfg | get --optional chat_id | default "" | into string)
    let token: TokenText = ($cfg | get --optional token | default "" | into string)
    if ($token | is-empty) or ($chat | is-empty) {
        print "send ERROR: telegram config is missing token/chat_id"
        return false
    }

    let payload: PayloadText = ({chat_id: $chat, text: $text} | to json)
    let curlCfg: CurlConfig = $"url = \"https://api.telegram.org/bot($token)/sendMessage\"\n"

    let tally: SendTally = (send-retries $curlCfg $payload $text $MAX_RETRIES)

    if not $tally.delivered {
        print $"send ERROR: FAILED after ($MAX_RETRIES) attempts — alert NOT delivered to Telegram. Last error: $tally.last_error"
        print $"send ERROR: message was: ($text | str substring 0..160)"
    }
    return $tally.delivered
}

# One attempt, as a value: the curl call is the probe and its answer is the
# event. effect: http via a child process — `complete` hands the exit code,
# stdout and stderr back as values.
def send-attempt [curlCfg: CurlConfig, payload: PayloadText, text: Message]: nothing -> SendStep {
    # The catch closure may not capture mutable vars, so it only builds a value.
    log-step "send attempt: posting to Telegram"
    let outcome: SendOutcome = (try {
        {kind: 'response', resp: ($curlCfg | ^curl -sS --config - --max-time 8 --header "Content-Type: application/json" --data $payload | complete), error: ''}
    } catch {|err|
        {kind: 'network', resp: {exit_code: 1, stdout: '', stderr: ''}, error: ($err.msg | str substring 0..200)}
    })

    let step: SendStep = (attempt_step $outcome)
    if $step.delivered {
        print $"sent: ($text | str substring 0..60)..."
    }
    $step
}

# effect: http + time — the retry arm: each attempt IS the event, `left` is
# the seed (recursion carries the state: no mut, no predicate loop), and the
# retry count stays the caller's constant.
def send-retries [curlCfg: CurlConfig, payload: PayloadText, text: Message, left: AttemptCount]: nothing -> SendTally {
    let step: SendStep = (send-attempt $curlCfg $payload $text)
    if $step.delivered {
        return {delivered: true, last_error: ''}
    }
    if $left <= 1 {
        return {delivered: false, last_error: $step.error}
    }
    if $step.wait_s > 0 {
        await-gap $step.wait_s
    }
    send-retries $curlCfg $payload $text ($left - 1)
}

# effect: time + job — one retry gap as a mailbox deadline over a silent timer
# job: lib/retry.nu's own await-gap shape (private there), so no blocking wait
# statement exists anywhere in this file.
def await-gap [seconds: Seconds]: nothing -> nothing {
    log-step $"retry gap ($seconds)s"
    let timer: JobId = (job spawn --auto-kill { try { job recv --timeout 1day } catch { } })
    try { job recv --timeout ($seconds * 1sec) } catch { }
    log-step "retry gap over"
    try { job kill $timer } catch { }
}

# One 💀 per job (~every 5 min while dead — never radio silence, bounded to
# 12/hour); the next job re-alerts.
def alert_dead_leg [flags: LoopFlags, mins: Minutes, iso: BeaconStamp]: nothing -> LoopFlags {
    if $flags.alerted_dead {
        return ($flags | update warned_poll false)
    }
    let sent: Flag = (send $"💀 watchdog: the Mac has not beaten for ($mins) min — last beacon ($iso). Internet cut, Mac asleep or dead: the Telegram bot fell with it.")
    $flags | update alerted_dead $sent | update undelivered (not $sent) | update warned_poll false
}

# The Mac reaches GitHub but not Telegram: different disease, different message.
def poll_fail_leg [flags: LoopFlags, mins: Minutes]: nothing -> LoopFlags {
    if $flags.warned_poll { return $flags }
    let sent: Flag = (send $"⚠️ watchdog: Mac alive — beacon ($mins) min old — but its Telegram poller fails. The Mac reaches GitHub but not Telegram.")
    $flags | update warned_poll $sent | update undelivered (not $sent)
}

def recovery_leg [flags: LoopFlags, mins: Minutes]: nothing -> LoopFlags {
    if $flags.alerted_dead {
        let sent: Flag = (send $"🔌 watchdog: the Mac beats again — beacon ($mins) min old.")
        return ($flags | update alerted_dead (not $sent) | update undelivered (not $sent) | update warned_poll false)
    }
    $flags | update warned_poll false
}

# Once-a-day proof the watchdog itself is alive (12:00 UTC = 09:00 ART; a
# delayed cron just skips the day). Only the healthy path says "vivo", as
# before: the proof is evidence that Mac → gist → GitHub works.
def daily_proof [flags: LoopFlags, healthy: Flag, first: Flag, mins: Minutes]: nothing -> LoopFlags {
    let hm: ClockInt = (date now | format date "%H%M" | into int)
    if not ($healthy and $first and ($hm >= 1200 and $hm < 1210)) { return $flags }
    let sent: Flag = (send $"🟡 watchdog vivo — Mac latiendo, beacon hace ($mins) min, poller ok.")
    $flags | update undelivered (not $sent)
}

def tick [flags: LoopFlags, stale_s: Seconds, poll_recent: Flag, mins: Minutes, iso: BeaconStamp]: nothing -> LoopFlags {
    if $stale_s > $STALE_AFTER_S { return (alert_dead_leg $flags $mins $iso) }
    if $poll_recent { return (poll_fail_leg $flags $mins) }
    recovery_leg $flags $mins
}

def simulate [minutes: Minutes]: nothing -> nothing {
    let sent: Flag = (send $"[TEST] 💀 watchdog: simulation — the Mac would go ($minutes) min without a beat. If you see this, the Mac→gist→GitHub→Telegram circuit is alive.")
    if not $sent {
        error make {msg: "CIRCUIT TEST FAILED — could not deliver test message to Telegram"}
    }
}

# effect: http get + the alert legs — one tick: read the beacon, decide, carry
# the new state. Each tick's answer is the event the next gap waits on.
def watch-tick [state: Ticker]: nothing -> Ticker {
    # Via the API, NOT the raw URL: gist.githubusercontent.com is CDN-
    # cached for minutes (measured live 30/10: a healthy beacon read as
    # 2 min stale → a FALSE 💀). The API answer is always fresh; the
    # gist is UNLISTED (secret-by-URL), so anonymous reads work and the
    # Actions token does not cover gists anyway (measured: 403).
    log-step "tick: reading the beacon"
    let api: UrlText = $"https://api.github.com/gists/($GIST_ID)"
    let beacon: GistBeacon = (http get $api | get files."beacon.json".content | from json)
    let stale_s: Seconds = ((now_epoch) - ($beacon.epoch | into int))
    let mins: Minutes = ($stale_s // 60)
    let poll_recent: Flag = ($beacon.poll_fail_recent? == true)
    let iso: BeaconStamp = ($beacon.iso | into string)
    let healthy: Flag = (($stale_s <= $STALE_AFTER_S) and (not $poll_recent))
    let ticked: LoopFlags = (tick $state.flags $stale_s $poll_recent $mins $iso)
    let proven: LoopFlags = (daily_proof $ticked $healthy $state.first $mins)
    {flags: $proven, first: false}
}

def main [--loop-seconds: Seconds = 0, --simulate-stale-minutes: Minutes = 0]: nothing -> nothing {
    # The forced path proves the whole circuit (runner → gist read →
    # Telegram send) without needing a real outage.
    if $simulate_stale_minutes > 0 {
        simulate $simulate_stale_minutes
        return
    }
    # The ticker's budget is the caller's deadline. A gist read is a PULL
    # signal with no event to subscribe to, so each tick IS the event and the
    # gap between ticks is a mailbox deadline (await-gap). 0 means one tick:
    # a periodic watch states its budget with --loop-seconds, which is also
    # the shape launchd provides when this runs as a timer.
    let ticks: Seconds = ([($loop_seconds // $POLL_EVERY_S) 1] | math max)
    if $loop_seconds <= 0 {
        log-step "one tick: pass --loop-seconds for a periodic watch (a deadline, never an open-ended daemon)"
    }
    let seed: Ticker = {flags: {alerted_dead: false, warned_poll: false, undelivered: false}, first: true}
    let opened: Ticker = (watch-tick $seed)
    let gaps: GapSeconds = (0..<($ticks - 1) | each {|_| $POLL_EVERY_S})
    let final: Ticker = ($gaps | reduce --fold $opened {|gap, state|
        await-gap $gap
        watch-tick $state
    })
    if $final.flags.undelivered {
        error make {msg: "WATCHDOG MUTE — one or more alerts could not be delivered to Telegram (see send ERROR lines above)"}
    }
}
