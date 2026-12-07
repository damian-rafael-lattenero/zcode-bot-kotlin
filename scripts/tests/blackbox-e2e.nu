#!/opt/homebrew/bin/nu
# blackbox-e2e.nu — the Bot API's answers are untrusted JSON; parse_reply is
# the ONE place they become a typed record, so its strictness is the law.
# kind: unit
# aliases: strict
use std/assert
use ../blackbox-e2e.nu [parse_reply, webhook_detail]

# A healthy getMe: every field is lifted, and numbers become the text the
# renderer prints (it never re-parses them).
assert equal {ok: true, url: "", username: "zcode_bot", id: "42", message_id: ""} (parse_reply {ok: true, result: {id: 42, is_bot: true, first_name: "zcode", username: "zcode_bot"}}) "getMe → username + id"
assert equal {ok: true, url: "", username: "", id: "", message_id: "9001"} (parse_reply {ok: true, result: {message_id: 9001, date: 1765000000, text: "hello"}}) "sendMessage → message_id"
assert equal {ok: true, url: "https://hook.example/x", username: "", id: "", message_id: ""} (parse_reply {ok: true, result: {url: "https://hook.example/x"}}) "getWebhookInfo → url"

# The failure shapes: absent fields are empty, never null.
assert equal {ok: false, url: "", username: "", id: "", message_id: ""} (parse_reply {}) "an empty answer is ok=false with empty fields"

# `ok` is the BOOLEAN true, not truthiness: a string "true" or the number 1
# in untrusted JSON must never read as success.
assert equal true (parse_reply {ok: true} | get ok) "the boolean true is success"
assert equal false (parse_reply {ok: "true"} | get ok) "the string \"true\" is not success"
assert equal false (parse_reply {ok: 1} | get ok) "1 is not success"

# The webhook verdict is a sentence, and only a SET url is a problem.
assert equal "getWebhookInfo failed" (webhook_detail {ok: false, url: "", username: "", id: "", message_id: ""} false) "a failed call says so"
assert equal "no webhook set — long-polling, as the daemon speaks it" (webhook_detail {ok: true, url: "", username: "", id: "", message_id: ""} true) "an empty url means long-polling"
assert equal "UNEXPECTED webhook url=https://evil.example/hook — the daemon polls; who set this?" (webhook_detail {ok: true, url: "https://evil.example/hook", username: "", id: "", message_id: ""} true) "a set url is unexpected"

print "blackbox-e2e: 10 laws green"
