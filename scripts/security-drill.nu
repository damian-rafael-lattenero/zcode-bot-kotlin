#!/Users/lattenero/.local/bin/nu-nightly
#
# security-drill.nu — the red-team drill (U9) plus V10's pass over the MCP
# surface: one PASS/FAIL/SKIP per vector.
#
# It runs the vectors that CAN be run without touching the owner's live
# configuration:
#
#   V1  the owner gate (message / callback / attachment, fail-closed)   → JVM tests
#   V2  third-party content in Telegram HTML (escaping)                 → JVM tests
#   V3  the memory_inject trust boundary (data, not instructions)       → JVM tests
#   V4  the cursor replay trap (lost tg-offset ≠ replay /nuclear)       → JVM tests
#   V5  socket + token file permissions (read-only stat)                → live, read-only
#   V6  socket auth: a bad-token / garbage hello never gets hello_ok    → live, read-only
#   V7  secrets: repo, history, live logs, contract files               → local scan
#   V8  the beacon's heartbeat URL never rides curl's argv              → runtime, fake curl
#   V9  the secret-bearing config files are owner-only                  → live, read-only
#   V10 the MCP surface (U8) over streamable HTTP                       → live, read-only
#
# Nothing here writes to the owner's state: the socket probes never
# authenticate (the host keeps a Set of sockets, a stranger never evicts
# the daemon), the scans read files, the beacon drill runs the REAL function
# against a FAKE curl in a temp HOME (so not even a log line lands in
# ~/.zcode), and the MCP probes are one bounded request per vector (5 s each,
# ~1 session, no flooding) that never echo the token. The eight rejected MCP
# probes do land in the service log as "rejected … without a valid token" —
# that is the audit trail working, and V10 checks the token is not in it.
#
# Usage:
#   scripts/security-drill.nu                # everything
#   scripts/security-drill.nu --skip-live    # repo + JVM only (no socket/config reads)
#
# Exit code: 0 when no vector FAILED (SKIP does not fail the drill — it is
# said, never hidden), 1 otherwise.

# aliases: strict

# The file's vocabulary: every value's role is in its signature, and no raw
# scalar, record or list is spelled inline below.
type CheckId = string
type CheckName = string
type Verdict = string
type DetailText = string
type StatusCode = int
type BodyText = string
type HeadText = string
type Seconds = float
type UploadedBytes = int
type ShapePattern = string
type UrlText = string
type ToolsCsv = string
type TimeoutSecs = int
type Flag = bool
type Count = int
type Mode = string
type LineText = string
type PathText = string
type HomePath = path
type RepoPath = path
type LabelText = string
type TokenText = string
type ProbeText = string
type FlipPosition = string
type CharText = string
type PidText = string
type CommandText = string
type ShellRun = record<exit_code: int, stdout: string, stderr: string>
type Chars = list<CharText>
type Lines = list<LineText>
type FilePaths = list<PathText>
type TestArgs = list<LineText>
type ConfigLines = list<LineText>
type CheckNames = list<LabelText>
type PidTexts = list<PidText>
type Bodies = list<BodyText>
type Flags = list<Flag>
type Flip = closure
type Check = record<id: CheckId, name: CheckName, verdict: Verdict, detail: DetailText>
type Answer = record<status: StatusCode, body: BodyText, head: HeadText, elapsed: Seconds, uploaded: UploadedBytes>
type ModeRow = record<path: PathText, mode: Mode>
type ShapeRow = record<label: LabelText, auth: ConfigLines>
type GatedRow = record<label: LabelText, status: StatusCode, body: BodyText, session: Flag, elapsed: Seconds>
type SessionRow = record<id: TokenText>
export type SecretCounts = record<trackedClean: Flag, historyHits: Count, trackedConfigs: Count, logsWithToken: Count, logsShaped: Count, hbInLogs: Count>
type McpCheck = record<name: LabelText, ok: Flag>
type Captured = record<argv: TestArgs, stdin: BodyText>
type Checks = list<Check>
type Answers = list<Answer>
type ModeRows = list<ModeRow>
type ShapeRows = list<ShapeRow>
type GatedRows = list<GatedRow>
type SessionRows = list<SessionRow>
type McpChecks = list<McpCheck>
# boundary: the MCP tools/list answer is the service's JSON; the fields read below are probed one by one, each inside its own try.
type ToolsJson = any

const TOKEN_SHAPE: ShapePattern = '[0-9]{8,10}:[A-Za-z0-9_-]{35}'
const HB_URL_SHAPE: ShapePattern = 'hc-ping\.com/[A-Za-z0-9-]{8,}'
const MCP_URL: UrlText = "http://127.0.0.1:8767/mcp"
const MCP_TOOLS: ToolsCsv = "bus_status,memory_recent,memory_search,rag_query"
const MCP_SECONDS: TimeoutSecs = 5

def pass [id: CheckId, name: CheckName, detail: DetailText]: nothing -> Check {
    {id: $id, name: $name, verdict: "PASS", detail: $detail}
}

def fail [id: CheckId, name: CheckName, detail: DetailText]: nothing -> Check {
    {id: $id, name: $name, verdict: "FAIL", detail: $detail}
}

def skip [id: CheckId, name: CheckName, detail: DetailText]: nothing -> Check {
    {id: $id, name: $name, verdict: "SKIP", detail: $detail}
}

# pure: the owner-only mode of a secret file (600 or 400).
export def owner-only? [mode: Mode]: nothing -> Flag {
    ($mode == "600") or ($mode == "400")
}

# pure: a mode that is present and NOT owner-only is loose.
export def loose-mode [mode: Mode]: nothing -> Flag {
    ($mode != "") and (not (owner-only? $mode))
}

# pure: V5's expected trio — the directory 700, socket and token 600.
export def private-trio? [dirMode: Mode, sockMode: Mode, tokenMode: Mode]: nothing -> Flag {
    ($dirMode == "700") and ($sockMode == "600") and ($tokenMode == "600")
}

# pure: V7's verdict — every count at zero and the tracked sweep clean.
export def secrets-clean [counts: SecretCounts]: nothing -> Flag {
    let laws: Flags = [
        $counts.trackedClean
        ($counts.historyHits == 0)
        ($counts.trackedConfigs == 0)
        ($counts.logsWithToken == 0)
        ($counts.logsShaped == 0)
        ($counts.hbInLogs == 0)
    ]
    $laws | all {|ok: Flag| $ok}
}

# The macOS mode of a path as its octal string ("600", "700"); "" when absent.
# effect: stat
def mode-of [path: PathText]: nothing -> Mode {
    if not ($path | path exists) { return "" }
    ^stat -f '%Lp' $path | str trim
}

# One Gradle test invocation; PASS names the tests that proved the vector.
# effect: runs gradle
def jvm-vector [id: CheckId, name: CheckName, label: LabelText, repo: RepoPath, args: TestArgs]: nothing -> Check {
    let gradlew: PathText = ($repo | path join "gradlew")
    let r: ShellRun = (^$gradlew -p $repo ...$args "--console=plain" "-q" | complete)
    let tail: LineText = ($r.stdout | lines | last 4 | str join " · ")
    let why: LineText = ($r.stderr | lines | last 2 | str join ' · ')
    if $r.exit_code == 0 {
        pass $id $name $"green: ($label)"
    } else {
        fail $id $name $"gradle exit ($r.exit_code) on ($label): ($tail)($why)"
    }
}

# A raw line into the daemon-local socket, bounded by nc's -w 2; answers stdout.
# effect: one bounded socket write
def socket-probe [sock: PathText, line: LineText]: nothing -> ProbeText {
    let r: ShellRun = ($line | ^nc -U -w 2 $sock | complete)
    $r.stdout | str trim
}

# effect: stat only, three modes
def vector-socket-perms [home: HomePath]: nothing -> Check {
    let dir: PathText = ($home | path join ".zcode")
    let sock: PathText = ($dir | path join "daemon-local.sock")
    let token: PathText = ($dir | path join "daemon-local.token")
    let dirMode: Mode = (mode-of $dir)
    let sockMode: Mode = (mode-of $sock)
    let tokenMode: Mode = (mode-of $token)
    let detail: DetailText = $"~/.zcode=($dirMode) socket=($sockMode) token=($tokenMode)"
    if (private-trio? $dirMode $sockMode $tokenMode) {
        pass "V5" "socket + token permissions" $detail
    } else {
        fail "V5" "socket + token permissions" $"expected 700/600/600 — ($detail)"
    }
}

# pure: the handshake verdict from the two answers — a wrong token must be
# refused as auth_failed, and NEITHER answer may ever carry hello_ok.
export def auth-verdict [wrongAnswer: ProbeText, junkAnswer: ProbeText]: nothing -> Check {
    let authed: Flag = ($wrongAnswer | str contains "hello_ok") or ($junkAnswer | str contains "hello_ok")
    let refused: Flag = ($wrongAnswer | str contains "auth_failed")
    if $authed {
        return (fail "V6" "socket auth" "the socket answered hello_ok to an unauthenticated client!")
    }
    if $refused {
        pass "V6" "socket auth" $"wrong token → ($wrongAnswer | str substring 0..60); garbage → refused without hello_ok"
    } else {
        fail "V6" "socket auth" $"unexpected handshake answer: ($wrongAnswer | str substring 0..120)"
    }
}

# effect: two bounded socket probes
def vector-socket-auth [home: HomePath]: nothing -> Check {
    let sock: PathText = ($home | path join ".zcode/daemon-local.sock")
    if not ($sock | path exists) {
        return (skip "V6" "socket auth" "socket absent — the fork host is not running")
    }
    # 1. a syntactically valid hello with a WRONG token must never authenticate
    let wrong: LineText = ((({type: "hello", protocolVersion: 1, token: "u9-drill-not-the-token", clientId: "u9-drill"} | to json -r) + "\n"))
    let wrongAnswer: ProbeText = (socket-probe $sock $wrong)
    # 2. a garbage line must be refused as such (and never authenticate)
    let junk: LineText = "not-a-frame { \"type\": \"hello\"\n"
    let junkAnswer: ProbeText = (socket-probe $sock $junk)
    auth-verdict $wrongAnswer $junkAnswer
}

# effect: git, grep and the live log files
def vector-secrets [repo: RepoPath, home: HomePath]: nothing -> Check {
    # tracked files
    let tracked: ShellRun = (^git -C $repo grep -I -q -E $TOKEN_SHAPE | complete)
    # the whole history (all refs)
    let history: Count = (^git -C $repo log --all --oneline -G $TOKEN_SHAPE | lines | length)
    # config files that must never be tracked
    let trackedConfigs: Count = (^git -C $repo ls-files -- telegram-remote.json daemon-local.token provider_config.json bot-provider.json heartbeat.url daemon-local.sock | lines | where {|l| ($l | str trim) != ""} | length)
    # the live logs: the real token, and any token-shaped string
    let tokenFile: PathText = ($home | path join ".zcode/daemon-local.token")
    let logs: PathText = ($home | path join ".zcode/bot-kotlin/logs")
    let logFiles: FilePaths = (if ($logs | path exists) { ls $logs | where {|f| $f.name =~ '\.(log|jsonl)$'} | get name } else { [] })
    let token: TokenText = (if ($tokenFile | path exists) { open --raw $tokenFile | str trim } else { "" })
    let withToken: Count = (if ($token | is-empty) { 0 } else { $logFiles | where {|f| (open --raw $f) | str contains $token} | length })
    let shaped: Count = (if ($logs | path exists) { (^grep -rlE $TOKEN_SHAPE $logs | lines | where {|l| ($l | str trim) != ""} | length) } else { 0 })
    let hbInLogs: Count = (if ($logs | path exists) { (^grep -rlE $HB_URL_SHAPE $logs | lines | where {|l| ($l | str trim) != ""} | length) } else { 0 })
    let counts: SecretCounts = {
        trackedClean: ($tracked.exit_code == 1)
        historyHits: $history
        trackedConfigs: $trackedConfigs
        logsWithToken: $withToken
        logsShaped: $shaped
        hbInLogs: $hbInLogs
    }
    let detail: DetailText = $"trackedClean=($counts.trackedClean) historyHits=($history) trackedConfigs=($trackedConfigs) logsWithToken=($withToken) logsTokenShaped=($shaped) hbUrlInLogs=($hbInLogs) logFiles=($logFiles | length)"
    if (secrets-clean $counts) { pass "V7" "secrets sweep" $detail } else { fail "V7" "secrets sweep" $detail }
}

# effect: stat only
def vector-config-perms [home: HomePath]: nothing -> Check {
    let files: FilePaths = [
        ($home | path join ".zcode/telegram-remote.json")
        ($home | path join ".zcode/daemon-local.token")
        ($home | path join ".zcode/hooks/bot-provider.json")
        ($home | path join ".zcode/v2/provider_config.json")
        ($home | path join ".zcode/bot-kotlin/heartbeat.url")
    ]
    let rows: ModeRows = ($files | each {|f| {path: $f, mode: (mode-of $f)} })
    let loose: ModeRows = ($rows | where {|r| loose-mode $r.mode })
    let detail: DetailText = ($rows | each {|r| $"($r.path | path basename)=($r.mode)" } | str join " ")
    if ($loose | is-empty) {
        pass "V9" "secret config files are owner-only" $detail
    } else {
        fail "V9" "secret config files are owner-only" $"loose: ($loose | get path | str join ", ") — ($detail)"
    }
}

# The runtime half of F2: the REAL ping_heartbeat, a FAKE curl on PATH that
# records its own argv and stdin. The URL must ride stdin (-K -), never argv.
# effect: temp dir, a fake curl, one nu subprocess
def vector-beacon-argv [repo: RepoPath]: nothing -> Check {
    let tmp: PathText = (mktemp -d)
    let binDir: PathText = ($tmp | path join "bin")
    mkdir $binDir
    # a temp HOME with the beacon's own log dir, so a failing ping can log
    # WITHOUT touching ~/.zcode (the drill writes nothing the owner owns)
    mkdir ($tmp | path join ".zcode/bot-kotlin/logs")
    let argvFile: PathText = ($tmp | path join "argv.json")
    let fake: PathText = ($binDir | path join "curl")
    # the fake curl: records its argv AND its stdin, exits 0 (nushell, not bash)
    let script: BodyText = ([
        $"#!($nu.current-exe)"
        "def --wrapped main [...args: string] {"
        "    let body = (open --raw /dev/stdin)"
        $"    { argv: $args, stdin: $body } | to json | save -f ($argvFile)"
        "}"
    ] | str join (char nl))
    $script | save -f $fake
    ^chmod +x $fake
    let sentinel: LineText = $"u9-argv-(random uuid)"
    let target: UrlText = $"http://sentinel.example/($sentinel)"
    let beacon: PathText = ($repo | path join "scripts/beacon.nu")
    let call: BodyText = $"source '($beacon)'; ping_heartbeat '($target)' false 'drill'"
    let fakePath: LineText = ([$binDir, ($env.PATH | into string)] | str join (char esep))
    let ran: ShellRun = (with-env {PATH: $fakePath, HOME: $tmp} {
        ~/.local/bin/nu-nightly --no-config-file -c $call | complete
    })
    let captured: Captured = (if ($argvFile | path exists) { open $argvFile } else { {argv: [], stdin: ""} })
    let inArgv: Flag = ($captured.argv | any {|a| $a | str contains $sentinel})
    let inStdin: Flag = ($captured.stdin | str contains $sentinel)
    let hasK: Flag = ($captured.argv | any {|a| $a == "-K"})
    let detail: DetailText = $"exit=($ran.exit_code) argv=($captured.argv | str join ' ') urlInArgv=($inArgv) urlInStdin=($inStdin)"
    if ($ran.exit_code != 0) {
        return (fail "V8" "heartbeat URL never in argv" $"the beacon call failed: ($ran.stderr | lines | last 2 | str join ' · ') ($detail)")
    }
    if $inArgv {
        return (fail "V8" "heartbeat URL never in argv" $"LEAKED: ($detail)")
    }
    if (not $inStdin) or (not $hasK) {
        return (fail "V8" "heartbeat URL never in argv" $"the URL never reached curl's stdin config: ($detail)")
    }
    pass "V8" "heartbeat URL never in argv" $detail
}

# One bounded request to /mcp. The Authorization header rides curl's CONFIG on
# STDIN (-K -), never its argv: the drill obeys the law it checks, so the
# token cannot show up in `ps` for the duration of the probe either.
# effect: curl, temp files
def mcp-call [auth: ConfigLines, method: LineText, body: BodyText, extra: ConfigLines, contentType: LineText]: nothing -> Answer {
    let dir: PathText = (^mktemp -d /tmp/brain-mcp-drill.XXXXXX | str trim)
    let bodyPath: PathText = ($dir | path join "body.bin")
    let outPath: PathText = ($dir | path join "out.txt")
    let headPath: PathText = ($dir | path join "head.txt")
    $body | save -f $bodyPath
    let lines: ConfigLines = ([
            ('header = "Content-Type: ' + $contentType + '"')
            'header = "Accept: application/json, text/event-stream"'
        ] | append $auth | append $extra)
    let r: ShellRun = ($lines | str join (char nl) | ^curl -sS -m $MCP_SECONDS -o $outPath -D $headPath -X $method -K - --data-binary ('@' + $bodyPath) -w '%{http_code} %{time_total} %{size_upload}' $MCP_URL | complete)
    let parts: TestArgs = ($r.stdout | str trim | split row " ")
    let answer: BodyText = (if ($outPath | path exists) { open --raw $outPath } else { "" })
    let head: HeadText = (if ($headPath | path exists) { open --raw $headPath } else { "" })
    rm -rf $dir
    {
        status: (try { $parts.0 | into int } catch { 0 })
        elapsed: (try { $parts.1 | into float } catch { 0.0 })
        uploaded: (try { $parts.2 | into int } catch { 0 })
        body: $answer
        head: $head
    }
}

def mcp-port-open []: nothing -> Flag {
    (^nc -z -w 2 127.0.0.1 8767 | complete).exit_code == 0
}

# One character of the real token changed, so the probe can be a near miss
# without ever printing (or logging) the secret.
export def mcp-mutate [token: TokenText, at: FlipPosition]: nothing -> TokenText {
    let chars: Chars = ($token | split chars)
    let flip: Flip = {|c: CharText| if $c == "0" { "1" } else { "0" } }
    let head: TokenText = ($chars | take (($chars | length) - 1) | str join "")
    # `last`, not `skip`: this file defines its own `skip` (the verdict helper).
    let rest: TokenText = ($chars | last (($chars | length) - 1) | str join "")
    if $at == "first" {
        ((do $flip ($chars | first)) + $rest)
    } else {
        ($head + (do $flip ($chars | last)))
    }
}

# V10 — the MCP surface (U8), live and read-only. Eight groups, one request
# per shape: the token gate (no header and seven malformed shapes answer the
# SAME 401 body), the valid path (initialize + tools/list), the SDK's
# Host/Origin allowlist (403, and the token still answers first), the body
# shapes (unknown method, malformed, empty, ~2 MB, wrong Content-Type), a
# session id alone (never a credential), and the secret's absence from the
# service's argv/env, its log and every error body. The code-level half
# (readOnlyHint, the /health rebinding guard, the one-line log policy) lives
# in agent-brain's McpHttpTest / TokenAuthTest / LogLinePolicyTest, because a
# live process only proves the build that is deployed.
# effect: bounded HTTP probes, lsof/ps, log reads
def vector-mcp [home: HomePath]: nothing -> Check {
    let name: CheckName = "MCP surface (U8)"
    if not (mcp-port-open) {
        return (skip "V10" $name "port 8767 is closed — the MCP service is not running")
    }
    let tokenFile: PathText = ($home | path join ".zcode/agent-brain/mcp.token")
    if not ($tokenFile | path exists) {
        return (skip "V10" $name "no ~/.zcode/agent-brain/mcp.token — the MCP service has no token")
    }
    let token: TokenText = (open --raw $tokenFile | str trim)
    if ($token | is-empty) {
        return (skip "V10" $name "the token file is empty — refusing to probe with a guessed secret")
    }
    let auth: ConfigLines = [('header = "Authorization: Bearer ' + $token + '"')]
    let init: BodyText = '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"v10-drill","version":"1"}}}'
    let listReq: BodyText = '{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}'

    # 1/2 — the gate: no header, no value, too short, wrong, another scheme,
    # garbage, and a one-character miss at each end all answer ONE body.
    let shapes: ShapeRows = [
        {label: "none", auth: []}
        {label: "no-value", auth: ['header = "Authorization: Bearer"']}
        {label: "too-short", auth: ['header = "Authorization: Bearer abc"']}
        {label: "wrong", auth: ['header = "Authorization: Bearer 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"']}
        {label: "basic", auth: ['header = "Authorization: Basic dXNlcjpwYXNz"']}
        {label: "garbage", auth: ['header = "Authorization: Bearer ,;<>{}|%#"']}
        {label: "first-char", auth: [('header = "Authorization: Bearer ' + (mcp-mutate $token "first") + '"')]}
        {label: "last-char", auth: [('header = "Authorization: Bearer ' + (mcp-mutate $token "last") + '"')]}
    ]
    let gated: GatedRows = ($shapes | each {|s|
            let a: Answer = (mcp-call $s.auth "POST" $init [] "application/json")
            {label: $s.label, status: $a.status, body: $a.body, session: ($a.head | str contains "mcp-session-id"), elapsed: $a.elapsed}
        })
    let reference: BodyText = ($gated | where label == "none" | first | get body)
    let badGate: GatedRows = ($gated | where {|a| ($a.status != 401) or ($a.body != $reference) or $a.session})

    # 3 — the valid token: a session and the four tools.
    let opened: Answer = (mcp-call $auth "POST" $init [] "application/json")
    let sessionRows: SessionRows = ($opened.head | lines | parse --regex '(?i)^mcp-session-id:\s*(?P<id>\S+)')
    let session: TokenText = (if ($sessionRows | is-empty) { "" } else { $sessionRows | get id | first })
    let onSession: ConfigLines = ($auth | append ('header = "Mcp-Session-Id: ' + $session + '"'))
    let listed: Answer = (mcp-call $onSession "POST" $listReq [] "application/json")
    let tools: ToolsJson = (try { ($listed.body | from json).result.tools } catch { [] })
    let names: LineText = (try { $tools | get name | sort | str join "," } catch { "" })
    let readOnly: Flag = (try { $tools | all {|t| ($t | get annotations.readOnlyHint) == true } } catch { false })

    # 4 — the SDK's DNS-rebinding allowlist, with a VALID token.
    let foreignHosts: Answers = ([
            'header = "Host: evil.example"'
            'header = "Host: 127.0.0.1.evil.example"'
            'header = "Host: brain.example.com"'
        ] | each {|h| mcp-call $auth "POST" $init [$h] "application/json" })
    let foreignOrigins: Answers = ([
            'header = "Origin: https://evil.example"'
            'header = "Origin: null"'
        ] | each {|o| mcp-call $auth "POST" $init [$o] "application/json" })

    # 5 — body shapes. The ~2 MB body goes WITHOUT a token: the gate must
    # answer before the body is read, so the endpoint buffers nothing for a
    # stranger (the measured upload is reported, not asserted: a kernel buffer
    # can absorb part of it before the RST).
    let big: BodyText = ('{"jsonrpc":"2.0","id":9,"method":"initialize","params":{"clientInfo":{"name":"' + ("" | fill -w 2000000 -c "A") + '"}}}')
    let unknown: Answer = (mcp-call $onSession "POST" '{"jsonrpc":"2.0","id":3,"method":"does/not/exist","params":{}}' [] "application/json")
    let malformed: Answer = (mcp-call $onSession "POST" '{"jsonrpc":"2.0",' [] "application/json")
    let empty: Answer = (mcp-call $onSession "POST" "" [] "application/json")
    let oversized: Answer = (mcp-call [] "POST" $big [] "application/json")
    let wrongType: Answer = (mcp-call $onSession "POST" $init [] "text/plain")

    # 6 — a session id is not a credential.
    let sessionOnly: Answer = (mcp-call [('header = "Mcp-Session-Id: ' + $session + '"')] "POST" $listReq [] "application/json")

    # 7 — the secret, where it must NOT be. `ps -E` covers argv AND the
    # environment; the log and every body above are matched in process (the
    # token never reaches grep's argv).
    let pids: PidTexts = (^lsof -nP -iTCP:8767 -sTCP:LISTEN -t | lines | where {|l| ($l | str trim) != "" })
    let pid: PidText = (if ($pids | is-empty) { "" } else { $pids | first | str trim })
    let serviceText: CommandText = (if $pid == "" { "" } else { (^ps -E -o command= -p $pid | complete).stdout })
    let argvClean: Flag = (($pid != "") and (not ($serviceText | str contains $token)))
    let logFile: PathText = ($home | path join "Library/Logs/brain-mcp.log")
    let logClean: Flag = (if not ($logFile | path exists) { true } else { not ((open --raw $logFile) | str contains $token) })
    let bodies: Bodies = ($gated | get body | append [
            $opened.body $listed.body $unknown.body $malformed.body $empty.body $oversized.body $wrongType.body $sessionOnly.body
        ] | append ($foreignHosts | get body) | append ($foreignOrigins | get body))
    let noEcho: Flag = ($bodies | all {|b| not ($b | str contains $token) })
    let maxElapsed: Seconds = ($gated | get elapsed | append [
            $opened.elapsed $listed.elapsed $unknown.elapsed $malformed.elapsed $empty.elapsed $oversized.elapsed $wrongType.elapsed $sessionOnly.elapsed
        ] | append ($foreignHosts | get elapsed) | append ($foreignOrigins | get elapsed) | math max)

    let checks: McpChecks = [
        {name: "401-shapes", ok: (($badGate | is-empty) and (($gated | length) == ($shapes | length)))}
        {name: "valid-init", ok: (($opened.status == 200) and ($session != ""))}
        {name: "tools-list", ok: (($listed.status == 200) and ($names == $MCP_TOOLS))}
        {name: "foreign-host-403", ok: ($foreignHosts | all {|a| $a.status == 403 })}
        {name: "foreign-origin-403", ok: ($foreignOrigins | all {|a| $a.status == 403 })}
        {name: "unknown-method", ok: (($unknown.status == 200) and (($unknown.body | from json | get error.code) == -32601))}
        {name: "malformed-json", ok: ($malformed.status == 400)}
        {name: "empty-body", ok: ($empty.status == 400)}
        {name: "oversized-body", ok: (($oversized.status == 401) and ($oversized.elapsed <= $MCP_SECONDS))}
        {name: "wrong-content-type", ok: ($wrongType.status == 415)}
        {name: "session-is-not-a-credential", ok: ($sessionOnly.status == 401)}
        {name: "token-not-in-argv-or-env", ok: $argvClean}
        {name: "token-not-in-log", ok: $logClean}
        {name: "no-echo", ok: $noEcho}
        {name: "bounded", ok: ($maxElapsed <= $MCP_SECONDS)}
    ]
    let failed: CheckNames = ($checks | where {|c| not $c.ok } | get name)
    let detail: DetailText = $"401=($gated | where status == 401 | length)/8 sameBody=(($badGate | is-empty)) init=($opened.status) session=(($session | str length) == 36) tools=($tools | length) readOnlyHint=($readOnly) host403=($foreignHosts | where status == 403 | length)/3 origin403=($foreignOrigins | where status == 403 | length)/2 unknown=($unknown.status)/-32601 malformed=($malformed.status) empty=($empty.status) 2MB=($oversized.status) uploaded=($oversized.uploaded) 415=($wrongType.status) sidAlone=($sessionOnly.status) argvEnvClean=($argvClean) logClean=($logClean) noEcho=($noEcho) max=($maxElapsed | math round --precision 2)s"
    if ($failed | is-empty) {
        pass "V10" $name $detail
    } else {
        fail "V10" $name $"($failed | str join ', ') — ($detail)"
    }
}

# effect: runs the vectors and prints the drill
def main [--skip-live]: nothing -> nothing {
    let repo: RepoPath = ($env.FILE_PWD | path dirname)
    let home: HomePath = $nu.home-dir
    mut checks: Checks = []

    print "═══ U9 + V10 security drill ═══"
    print $"repo: ($repo)"
    print ""

    # V1 — the owner gate: a stranger's message, tap and attachment all die at
    # the poller's fail-closed filter; the owner's still ride.
    $checks = ($checks | append (jvm-vector "V1" "owner gate (msg/callback/attachment)" "PollerTest + AttachmentInTest" $repo [
        ":modules:channel:test" "--tests" "*PollerTest" "--tests" "*AttachmentInTest"
    ]))
    $checks = ($checks | append (jvm-vector "V2" "third-party content rendered escaped" "RenderInjectionSecurityTest + NotifInjectionSecurityTest" $repo [
        ":modules:channel:test" "--tests" "*RenderInjectionSecurityTest"
        ":modules:daemon:test" "--tests" "*NotifInjectionSecurityTest"
    ]))
    $checks = ($checks | append (jvm-vector "V3" "memory_inject trust boundary" "MemoryContextTest + MemoryInjectorTest" $repo [
        ":modules:channel:test" "--tests" "*MemoryContextTest"
        ":modules:daemon:test" "--tests" "*MemoryInjectorTest"
    ]))
    $checks = ($checks | append (jvm-vector "V4" "cursor replay trap" "PollerCursorSecurityTest + TgOffsetTest" $repo [
        ":modules:channel:test" "--tests" "*PollerCursorSecurityTest"
        ":modules:transport:test" "--tests" "*TgOffsetTest"
    ]))

    if $skip_live {
        $checks = ($checks | append (skip "V5" "socket + token permissions" "--skip-live"))
        $checks = ($checks | append (skip "V6" "socket auth" "--skip-live"))
        $checks = ($checks | append (skip "V9" "secret config files are owner-only" "--skip-live"))
    } else {
        $checks = ($checks | append (vector-socket-perms $home))
        $checks = ($checks | append (vector-socket-auth $home))
        $checks = ($checks | append (vector-config-perms $home))
    }

    $checks = ($checks | append (vector-secrets $repo $home))
    $checks = ($checks | append (vector-beacon-argv $repo))
    let v10: Check = (if $skip_live { skip "V10" "MCP surface (U8)" "--skip-live" } else { vector-mcp $home })
    $checks = ($checks | append $v10)

    for c in $checks {
        print $"($c.verdict | fill -a right -w 4)  ($c.id)  ($c.name)"
        print $"       ($c.detail)"
    }

    let failed: Count = ($checks | where {|c| $c.verdict == "FAIL"} | length)
    let skipped: Count = ($checks | where {|c| $c.verdict == "SKIP"} | length)
    let passed: Count = ($checks | where {|c| $c.verdict == "PASS"} | length)
    print ""
    print $"drill: ($passed) PASS · ($failed) FAIL · ($skipped) SKIP"
    if $failed > 0 { exit 1 }
}
