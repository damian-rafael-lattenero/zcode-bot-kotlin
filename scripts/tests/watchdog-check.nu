#!/opt/homebrew/bin/nu
# watchdog-check.nu — one sendMessage attempt's verdict as a value: delivered,
# the error sentence, and how long to wait. The retry loop just applies it.
# kind: unit
# aliases: strict
use std/assert
use ../watchdog-check.nu [response_step]

# The healthy answer: delivered, no error, no wait.
assert equal true (response_step {ok: true} | get delivered) "ok=true delivers"
assert equal "" (response_step {ok: true} | get error) "a delivery carries no error"
assert equal 0 (response_step {ok: true} | get wait_s) "a delivery waits zero"

# Flood control names its own wait (10 s), and the error keeps Telegram's
# code and sentence.
assert equal false (response_step {ok: false, error_code: 429, description: "Too Many Requests: retry after 5"} | get delivered) "429 is not delivered"
assert equal 10 (response_step {ok: false, error_code: 429, description: "Too Many Requests: retry after 5"} | get wait_s) "429 waits the flood-control ten"
assert equal "Telegram API code=429 desc=Too Many Requests: retry after 5" (response_step {ok: false, error_code: 429, description: "Too Many Requests: retry after 5"} | get error) "429's sentence is kept"

# Every other refusal waits the plain backoff and still names its cause.
assert equal 5 (response_step {ok: false, error_code: 400, description: "Bad Request: chat not found"} | get wait_s) "400 waits the plain backoff"
assert equal "Telegram API code=400 desc=Bad Request: chat not found" (response_step {ok: false, error_code: 400, description: "Bad Request: chat not found"} | get error) "400's sentence is kept"

# The untrusted shapes: missing fields become visible unknowns, never blanks.
assert equal "Telegram API code=? desc=unknown" (response_step {} | get error) "an empty answer names both unknowns"
assert equal 5 (response_step {} | get wait_s) "an empty answer still retries"
assert equal "Telegram API code=429 desc=unknown" (response_step {ok: false, error_code: 429} | get error) "a 429 without a description is still 429"

# `ok` is the BOOLEAN true: a string "true" in the reply never reads as a
# delivery. And a true ok short-circuits before any error code is read.
assert equal false (response_step {ok: "true"} | get delivered) "the string \"true\" is not a delivery"
assert equal true (response_step {ok: true, error_code: 429} | get delivered) "ok=true wins over a stale code"

print "watchdog-check: 12 laws green"
