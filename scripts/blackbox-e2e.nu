#!/Users/lattenero/.local/bin/nu-nightly
#
# BLACKBOX E2E — the Kotlin Telegram bot's REAL surfaces, from the OUTSIDE.
#
# What a test suite cannot see: the token working, the wire reachable,
# Telegram's own answer. This script hits the Bot API's READ-ONLY surfaces
# (getMe, getWebhookInfo) and, ONLY when the owner exports a test chat id,
# one send-only hello (sendMessage) — the only write it will ever do.
# The LIVE command sends need his phone: the script prints the manual
# checklist the bot's nine commands deserve (the verdict table lives in
# the audit report; this is the routine that keeps it true).
#
# Token: $env.ZBB_TOKEN, else ~/.zcode/telegram-remote.json (READ-ONLY —
# the daemon's own config, never written here).
# Optional send test: $env.ZBB_TEST_CHAT_ID (skip silently when absent).
#
# aliases: strict

type UrlText = string
type PathText = string
type Message = string
type DetailText = string
type Flag = bool
type TokenText = string
type ChatIdText = string
type MethodText = string
type UserName = string
type UserId = string
type MessageId = string
type MarkText = string
export type TgReply = record<ok: Flag, url: UrlText, username: UserName, id: UserId, message_id: MessageId>
type Check = record<name: string, ok: bool, detail: string>
type Checks = list<Check>

const API: UrlText = "https://api.telegram.org"
const REMOTE_CONFIG: PathText = "~/.zcode/telegram-remote.json"

# boundary: the Bot API answers untrusted JSON; parse_reply reads every field once.
type HttpJson = any

# The wire shape every reply is parsed into exactly once.
export def parse_reply [raw: HttpJson]: nothing -> TgReply {
    let ok: Flag = (($raw | get --optional ok | default false) == true)
    let result: HttpJson = ($raw | get --optional result | default {})
    {
        ok: $ok
        url: ($result | get --optional url | default "" | into string)
        username: ($result | get --optional username | default "" | into string)
        id: ($result | get --optional id | default "" | into string)
        message_id: ($result | get --optional message_id | default "" | into string)
    }
}

# The token: env first, the daemon's config (read-only) as fallback.
def resolve_token []: nothing -> TokenText {
    let present: Flag = (($env | get --optional ZBB_TOKEN) != null)
    if $present {
        return ($env.ZBB_TOKEN | into string | str trim)
    }
    let cfg: PathText = ($REMOTE_CONFIG | path expand | into string)
    if not ($cfg | path exists) { return "" }
    let parsed: HttpJson = (try { open --raw $cfg | from json } catch { {} })
    let tok: TokenText = ($parsed | get --optional token | default "" | into string)
    if ($tok | is-empty) { return "" }
    $tok | str trim
}

# One Bot API call, parsed; an unreachable wire is ok=false (never an exception).
def tg [token: TokenText, method: MethodText]: nothing -> TgReply {
    let raw: HttpJson = (try {
        http get $"($API)/bot($token)/($method)"
    } catch {
        null
    })
    parse_reply $raw
}

export def webhook_detail [hook: TgReply, ok: Flag]: nothing -> DetailText {
    if not $ok { return "getWebhookInfo failed" }
    if ($hook.url | is-empty) { return "no webhook set — long-polling, as the daemon speaks it" }
    $"UNEXPECTED webhook url=($hook.url) — the daemon polls; who set this?"
}

# The ONE permitted write: a send-only hello to the owner's TEST chat.
def test_send_check [token: TokenText, chat: ChatIdText]: nothing -> Check {
    let sent: TgReply = (tg $token $"sendMessage?chat_id=($chat)&text=:blackbox-e2e%20hello%20—the%20wire%20is%20alive")
    let detail: DetailText = (if $sent.ok {
        $"delivered message_id=($sent.message_id) to ($chat)"
    } else {
        "sendMessage failed — chat id wrong or bot blocked?"
    })
    {name: "sendMessage (test chat)", ok: $sent.ok, detail: $detail}
}

def render [checks: Checks]: nothing -> nothing {
    for c in $checks {
        let mark: MarkText = (if $c.ok { "PASS" } else { "FAIL" })
        print $"($mark)  ($c.name) — ($c.detail)"
    }
}

# The owner's manual half — the live sends only his phone can make true.
def checklist []: nothing -> nothing {
    print ""
    print "═══ MANUAL CHECKLIST (the phone half) ═══"
    print "/help        → the nine, exactly as the «/» menu"
    print "/tasks       → conversations by project, 🟢 rows, 🎯 on the active"
    print "/tasks n     → binds the n-th row («🎯 Active conversation: …»)"
    print "/tasks @sid  → same bind as the button tap"
    print "/tasks new   → next free text CREATES (first message lands in the draft)"
    print "/all_tasks   → loose conversations included · /all_tasks n picks"
    print "free text    → lands in the OPEN conversation (never creates one)"
    print "free text mid-turn → «⏳ The Mac is busy…» + ⚡/⏳ question; ⚡ pushes NOW"
    print "/status      → context, active title, model line, running-now list, live view"
    print "/plan        → plan/model/effort menu; each tap applies ONE field"
    print "/plan 📌     → copies the conversation's selection to the app default"
    print "/stop        → soft stop of the active turn + 💀 confirm row"
    print "/stop go     → 💀 Hard stop: every run"
    print "/nuclear     → ☢️ card + Confirm/Cancel · Cancel touches nothing"
    print "/nuclear go  → the full ladder (stopAll → kills → app bootout → reconnect)"
    print "/quota       → coding-plan credits, resets, ⚠️ at ≥75% (fork caveat: not_configured)"
    print "/subagents   → the live lanes + thought counts (or the honest «works alone»)"
    print "CoT cajita   → 🧠 cot expands, ⤴️ plegar folds"
    print "UNKNOWN cmd  → 🤷 banner, never forwarded to a conversation"
}

def main []: nothing -> nothing {
    let token: TokenText = (resolve_token)
    if ($token | is-empty) {
        print "SKIP  no token — export ZBB_TOKEN (or let the script read ~/.zcode/telegram-remote.json read-only)"
        checklist
        exit 1
    }

    let me: TgReply = (tg $token "getMe")
    let me_detail: DetailText = (if $me.ok { $"bot @($me.username) id=($me.id)" } else { "getMe failed — token dead or wire down?" })

    let hook: TgReply = (tg $token "getWebhookInfo")
    let hook_detail: DetailText = (webhook_detail $hook $hook.ok)

    # The ONE permitted write. Skipped entirely (no check row) when no test
    # chat id is exported.
    let test_chat: ChatIdText = ($env | get --optional ZBB_TEST_CHAT_ID | default "" | into string)
    let send_checks: Checks = (if ($test_chat | is-empty) { [] } else { [(test_send_check $token $test_chat)] })

    let checks: Checks = ([
        {name: "getMe (identity)", ok: $me.ok, detail: $me_detail},
        {name: "getWebhookInfo (poll surface)", ok: $hook.ok, detail: $hook_detail},
    ] ++ $send_checks)

    render $checks
    checklist
    if not (($checks | where ok == false | length) == 0) {
        exit 1
    }
}
