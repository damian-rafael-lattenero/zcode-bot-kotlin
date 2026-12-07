#!/Users/lattenero/.local/bin/nu-nightly
# deploy-recorder.nu — B0: build + install the golden replay recorder.
#
# ADDITIVE ONLY: this touches nothing of the running Python bot (zero
# behavior change, the B0 contract). It installs a NEW LaunchAgent
# (com.zcode.bot-recorder) that snapshots ~/.zcode/hooks/state every 60 s
# into ~/.zcode/bot-recordings/ (never inside any repo).
#
# Migrated from deploy-recorder.sh on 2026-11-02.
#
# aliases: strict

use /Users/lattenero/Scripts/lib/deploy.nu *

type LabelText = string
type RepoPath = path
type HomePath = path
type DestPath = path
type RecordingsPath = path
type BuiltPath = path
type RecorderPath = path
type TraceName = path
type TraceKind = string
type TraceText = string
type Flag = bool
type TraceTable = table<name: TraceName, type: TraceKind, size: filesize, modified: datetime>

const LABEL: LabelText = "com.zcode.bot-recorder"

# The day-file filter, as a predicate: only replay-*.jsonl traces count.
# `ls` answers full paths, so the basename is what the pattern is written
# against. Exported so the filter is a value a test can pin.
export def is-replay-trace [name: TraceText]: nothing -> Flag {
    (($name | path basename) =~ 'replay-.*\.jsonl$')
}

def main []: nothing -> nothing {
    let repo: RepoPath = ($env.FILE_PWD | path dirname)
    let home: HomePath = $nu.home-dir
    let dest: DestPath = ($home | path join ".zcode/bot-recorder")
    let recordings: RecordingsPath = ($home | path join ".zcode/bot-recordings")

    step "building (Gradle daemon on 25)"
    cd $repo
    ^./gradlew -q :modules:recorder:installDist detekt test

    step $"installing to ($dest)"
    mkdir $dest
    mkdir $recordings
    rm -rf ($dest | path join "bin") ($dest | path join "lib")
    let built: BuiltPath = ($repo | path join "modules/recorder/build/install/recorder")
    ^/bin/cp -R $"($built)/." $"($dest)/"

    step $"LaunchAgent ($LABEL)"
    bootstrap-agent $repo $LABEL

    step "first pass (manual)"
    let recorder: RecorderPath = ($dest | path join "bin/recorder")
    ^$recorder --state-dir ($home | path join ".zcode/hooks/state") --out-dir $recordings

    let traces: TraceTable = (ls $recordings | where {|row| is-replay-trace $row.name} | sort-by modified -r)
    if ($traces | length) == 0 {
        die $"no replay trace written under ($recordings)"
    }
    step $"trace: (($traces | first).name)"
    print 'done. Verify tomorrow that the day file keeps growing; two weeks of traces gate B1.'
}
