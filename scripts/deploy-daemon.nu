#!/Users/lattenero/.local/bin/nu-nightly
# deploy-daemon.nu — build + install the Kotlin daemon (zconn/spectator +
# channel/live view + getUpdates poller) and its LaunchAgent. The daemon is
# the LIVE bot since the 30/10 cutover; Python is retired. It reads the
# fork's CLI logs and writes under ~/.zcode/bot-kotlin (ADR-023).
#
# Migrated from deploy-daemon.sh on 2026-11-02. Typed end to end; the
# interpreter is pinned by the shebang (nu-nightly 0.116.2-nightly.28).
#
# aliases: strict

use /Users/lattenero/Scripts/lib/deploy.nu *

type LabelText = string
type RepoPath = path
type HomePath = path
type DestPath = path
type DataPath = path
type StateDir = path
type FilePath = path
type BuiltPath = path
type LogPath = path
type StateText = string
type LineText = string
type Lines = list<LineText>
type Flag = bool
type EpochSeconds = int
type ShellRun = record<exit_code: int, stdout: string, stderr: string>

const LABEL: LabelText = "com.zcode.bot-daemon"

# armed? / wait-armed ride the hub's lib/deploy.nu (tested:
# /Users/lattenero/Scripts/tests/lib/deploy.nu) — one source for the watcher
# and the catch-recheck (the 22/11 audit: it rode twice, verbatim).

def main []: nothing -> nothing {
    let repo: RepoPath = ($env.FILE_PWD | path dirname)
    let home: HomePath = $nu.home-dir
    let dest: DestPath = ($home | path join ".zcode/bot-daemon")
    let data: DataPath = ($home | path join ".zcode/bot-kotlin")
    let state_dir: StateDir = ($data | path join "state")

    # THE HEALER'S DOOR (bot-healer.nu): a deploy is SUPPOSED to leave the
    # daemon down for a minute or two. The marker tells the healer to stand
    # down; it ages out on its own (15 min) if this script never returns.
    mkdir $state_dir
    (date now | format date "%s") | save -f ($state_dir | path join "deploying")

    step "building (Gradle daemon on 25)"
    announce "🚀 deploy Bot Kotlin espejo ZCode 1/4 — building (Gradle + detekt + tests; el build es el tramo largo)"
    cd $repo
    # the build is the first thing that can kill the deploy: capture it (a
    # bare external failing would just stop the script — the phone would sit
    # blind) and speak the failure LOUD
    let build: ShellRun = (do { ^./gradlew -q :modules:daemon:installDist detekt test } | complete)
    print $build.stdout
    if $build.exit_code != 0 {
        print -e $build.stderr
        announce-loud "❌ <b>KOTLIN BOT DEPLOY (ZCODE) FAILED</b> — the build (Gradle/detekt/tests) fell; the daemon keeps the previous one"
        die $"the build failed: exit ($build.exit_code)"
    }

    step $"installing to ($dest)"
    announce "🚀 deploy Bot Kotlin espejo ZCode 2/4 — installing"
    mkdir $dest
    mkdir $state_dir
    mkdir ($data | path join "shadow")
    mkdir ($data | path join "logs")
    rm -rf ($dest | path join "bin") ($dest | path join "lib")
    let built: BuiltPath = ($repo | path join "modules/daemon/build/install/daemon")
    ^/bin/cp -R $"($built)/." $"($dest)/"

    # THE DESIGNED CARD's tools (3/12): render.mjs + Shiki under
    # ~/.zcode/bot-kotlin/tools/carbon. LOUD but never fatal — a failed
    # install leaves the silicon press as the honest fallback.
    step "carbon tools (Chrome + Shiki card renderer)"
    let carbon: ShellRun = (do { ^/Users/lattenero/.local/bin/nu-nightly ($repo | path join "scripts/install-carbon.nu") } | complete)
    if $carbon.exit_code != 0 {
        print -e $carbon.stderr
        announce-loud "⚠️ <b>carbon tools NOT installed</b> — the bot paints silicon cards (the fallback); check the deploy log"
    } else {
        print ($carbon.stdout | str trim)
    }

    # The healer is installed BEFORE the daemon's own restart: if the
    # bootstrap below ever fails, this is the job that brings it back.
    step "LaunchAgent com.zcode.bot-healer (the bot's own dead-man's switch)"
    announce "🚀 deploy Bot Kotlin espejo ZCode 3/4 — LaunchAgents (healer + daemon)"
    bootstrap-agent $repo "com.zcode.bot-healer"

    step $"LaunchAgent ($LABEL) \(KeepAlive: launchd is the dumb outer ring\)"
    let started: EpochSeconds = (date now | format date "%s" | into int)
    bootstrap-agent $repo $LABEL

    step "verification: first heartbeat + armed state (deadline 45s)"
    announce "🚀 deploy Bot Kotlin espejo ZCode 4/4 — verification (heartbeat + armed state, deadline 45 s)"
    let hb: FilePath = ($state_dir | path join "hb-zconn-shadow")
    let zconn: FilePath = ($state_dir | path join "zconn.json")
    let ok: Flag = (wait-armed $hb $zconn $started 45sec)
    if not $ok {
        print -e "✗ daemon did not arm — last words:"
        let state: StateText = (do { ^launchctl print $"gui/(user-id)/($LABEL)" } | complete | get stdout)
        print $state
        let err: LogPath = ($data | path join "logs/launchd.err.log")
        for line in (tail-lines $err 5) {
            print -e $line
        }
        announce-loud "❌ <b>KOTLIN BOT DEPLOY (ZCODE) FAILED</b> — the daemon did NOT arm in 45 s (missing heartbeat); check the deploy log"
        exit 1
    }
    log $"heartbeat: (^stat -f '%Sm' $hb | str trim)"
    log $"state: (open --raw $zconn | str trim)"
    let daemon_log: LogPath = ($data | path join "logs/daemon.jsonl")
    let last: Lines = (tail-lines $daemon_log 1)
    if ($last | length) > 0 {
        log $"log tail: ($last | first)"
    }
    # the deploy is over: the healer owns the daemon again
    rm -f ($state_dir | path join "deploying")
    announce-loud "🔥 <b>DEPLOY BOT KOTLIN (ZCODE) COMPLETO</b> — daemon armado y verificado (heartbeat + zconn); canal, poller y send vivos"
    print 'done. Live daemon armed: channel + getUpdates poller + send (daemon.json is the knob).'
    print 'Health: ~/.zcode/bot-kotlin/state/hb-channel · hb-poller · hb-zconn-shadow; log: logs/daemon.jsonl.'
}
