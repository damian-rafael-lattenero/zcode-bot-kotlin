# Code rendering on Telegram — the measured laws (25/11/2026)

> Why the bot shapes long shell lines instead of trusting the client to scroll.
> Every claim below was measured on the owner's phone, not assumed.

## 1. The phone wraps EVERY code block

Probe A–D (25/11, four silent messages to the owner's chat):

| Probe | Shape | Result |
|---|---|---|
| A | classic `<pre><code class="language-kotlin">` | wraps — **no horizontal scroll** |
| B | classic bare `<pre>` | wraps |
| C | classic `<pre><code class="language-nu">` | wraps, label shown, no colors |
| D | classic `<pre><code class="language-bash">` over Nushell code | wraps, Bash colors |

The 24/11 "scroll law" (classic `<pre>` scrolls, rich `pre` wraps) is
**desktop-only**. On the phone no shape scrolls — tagged or bare, classic or
rich. Any comment in this repo that says otherwise predates this probe.

## 2. What each shape actually buys

| Shape | Label | Copy (tap header) | Colors | Scroll |
|---|---|---|---|---|
| classic `<pre><code class="language-X">` | yes | yes | yes, if X has a grammar | never |
| classic bare `<pre>` | no | no | no | never |
| rich `pre` (`language` field) | no (renders plain) | no | no | never |

So the language tag buys the label, the copy affordance and the client
highlighter — **not** width. Rich `pre` is still right where the rich
structure matters (the live card's instant prose); code bodies stay classic.

## 3. The highlighter is libprisma (prism.js port)

The client bundles `TelegramMessenger/libprisma`. Grammars relevant to this
fleet: `kotlin`/`kt`/`kts`, `json`, `yaml`, `diff`, `docker`, `gradle`,
`groovy`, `toml`, `ini`, `sql`, `csv`, `http`, `log`, `makefile`,
`shell-session`, `powershell`, `bash`/`sh`/`shell`, `java`, `scala`, `c`,
`cpp`, `csharp`, `go`, `rust`, `swift`, `python`, `ruby`, `php`, `lua`,
`markdown`, `xml`/`html`, `css`.

**Nushell has no grammar** (`nu`, `nushell` are absent). A `nu` block shows
the label and copies, but stays uncolored. Aliasing it to `bash` would color
it and lie in the label; `CodeLang.SHELL = "nu"` keeps the label honest.

## 4. Width policy: shape the line, never the lane

Because the client wraps at arbitrary points, the only width answer is
server-side and semantic:

- `CommandShape.shape` breaks a long shell line at its **unquoted `|`** and
  never mid-token (`LINE_CP = 50`). Applied by every renderer that emits a
  shell command (`LiveTurn`, `TranscriptFeed`, `ToolOutputPages`, `ToolBox`,
  `TurnDigest`).
- Non-shell long lines (Kotlin, JSON, logs) still wrap where they fall —
  there is no semantic seam to break on. Pretty-printing JSON is the one
  honest lever left.

## 5. If true horizontal scroll is ever required

Only three roads, each trades something away:

1. **Telegram Desktop** — its code blocks do scroll; the phone is the limit.
2. **File attachment** (`.nu`, `.kt`, `.md`) — scrolls and copies whole,
   but leaves the inline bubble.
3. **PNG render** (silicon, the owner's teal palette) — colors and zero
   wrapping, but a tap-to-open viewer with pinch-zoom, no copy.

The bot offers road 3 on demand: code boxes and their outputs carry the
`📸` row (`PngShots` registry + `PngTaps` edge, palette A `#0B3B3C` +
OneHalfDark). The image flies ONLY on the tap — never a stream of photos.
NO image is wrapped (the owner, 25/11): every render grows as wide as its
longest line, and `PngRender.wrap` runs only when that render comes out past
Telegram's photo ceilings — the same last-resort law the diff drawer follows.

## 6. Caps that bound the code bodies

`CH_REPLY = 3900` classic · `RICH_CP = 12000` rich HTML house cap (API
ceiling 32768 cp / 500 blocks) · `BLOCK_CP = 3500` rich page/block ·
`PAGE_CP = 2800` tool-output page · `COMMAND_CLOSE_CP = 1000` command in a
box header · `COMMAND_CHUNK_CP = 3000` long-command message.

## 7. A diff opens SIDE BY SIDE by default — the unified view is its second door (4/12)

An edit/multiedit close carries TWO image doors: `📸 Side by side` paints
the diff the way an IDE does (`DiffShot` builds the rows, `DiffPng` draws
them in AWT — no browser, no external binary), and `📸 Unified` paints the
same hunk as one stream in the designed card (Chrome: `+`/`−` rows
colored, the file in the subtitle; the mono card when the stack is
missing). Both photos reply to the message; the side-by-side stays the
default reading.

- two columns with the REAL line numbers, red cells on the old side, green
  on the new, and the **changed middle** — the span two lines do not share —
  on a hotter tone inside each cell;
- the bot's numbered format (`- 4 │ code`) and a standard unified diff both
  parse: the marker is the sign, the numbers are a gift;
- a plan with only additions (a fresh file) or only deletions keeps ONE
  column — an empty side would waste half the phone's width;
- a line is NEVER wrapped and never ends in dots (the owner, 25/11): the
  column takes the whole line, however long it is — the image grows sideways
  and the owner zooms. There is no fixed column cap: the width comes from the
  longest line, and the column narrows (wrapping the line) only when even a
  1× paint would pass Telegram's 10 000-px ceiling — a wrapped line beats a
  missing image;
- the column width comes from the longest line of the plan, so a short diff
  makes a narrow image instead of a 6:1 banner;
- the canvas is painted at the largest integer scale that still fits the
  pixel ceiling (up to 3×): the photo may look small on the phone, but a
  zoom finds real glyphs, and the height pads so the aspect never passes 8:1;
- 60 rows is the ceiling, and the last line says how many stayed behind;
- file headers (`--- a/x`, `+++ b/x`), hunk headers and the no-newline
  marker are not changes — the first sample drew them as a pair of paths.

Measured on the 25/11 five-shape album; enforced by `DiffShotTest` and
`DiffPngTest`.

## 8. Born-as-image messages — the carbon lane (3/12)

The owner's order: «every possible message in the main bot that is not the
firehose I want to be png carbon images, I want to read them beautifully»
[translated]. The 25/11 doors above are ON DEMAND; the carbon lane is the
default for **born-once main-lane messages** — the digest, the seal record
and answer, turn notifications, zconn's incidents and every command answer
(`/tasks`, `/help`, `/status`, the fleet tables, `/diff`…).

- **Scope is the born-once set.** Live-edited cards stay text: question
  boards, `/mode` and `/plan_model_effort` menus (the mirror edits them on
  `config_option_update`), and the `/deploy` targets card (its rows die in
  place as each target fires). Telegram cannot re-paint a photo; a card
  whose update is an EDIT keeps its text shape. The firehose (live card,
  transcript feed, boxes, CoT) is untouched — it is breadth, not reading.
- **Image-only.** No caption, no text twin (the owner's 3/12 call): the
  photo IS the message. Its buttons — the digest's 👍/👎 row — ride the
  LAST page; an album cannot carry a `reply_markup`, so a buttoned body
  sends that last page as its own photo and albums the rest.
- **The designed card (3/12, the owner: «like carbon, like markdown with
  titles subtitles, colours, highlights»).** One typed document
  (`CarbonDoc`: title, symbol, subtitle, badge, blocks) has TWO renderings:
  - **Chrome + Shiki** — the beautiful path. `CarbonHtml` writes a
    self-contained HTML page (teal gradient canvas, titled card, markdown
    prose with bold/inline-code/links, real HTML tables with zebra rows and
    numeric right-alignment, a language chip and line count over every code
    block, colored diff rows, a footer); `render.mjs` highlights the code
    with Shiki (`one-dark-pro`) and `HtmlPress` screenshots the exact card
    through headless Chrome + CDP at 2× device pixels (1.5×, 1× only when
    the photo ceilings refuse). Emoji render here — Chrome has the system
    emoji font.
  - **Silicon** — the fallback when node/Chrome/Shiki are missing: the same
    document as a well-formed mono string (`CarbonText.plain`): `◆ DIGEST`
    header + rule, `▸ Step N · after <tool>`, `● Answer`, `── lang ──`
    rails, box tables. Emoji are dropped here (Hack has no emoji glyphs and
    the Apple Color Emoji fallback panics silicon, measured 3/12).

  The card's title is the digest's `Digest` + the turn title, and for a
  message its first short line; a one-line message IS the title. Tables (nu
  boxes and markdown pipes alike) become real tables. Nothing is wrapped up
  front.
- **Same ceilings, no truncation.** `CarbonPages` splits a document into
  pages at ~3 200 CSS px (code cut by 40-line units, prose by paragraph,
  a heading never dangles), each page keeping the title and a `N/M` mark;
  albums cap at 10 and chunk. A tap's 400-line cap says «in the text above»
  — a born image has no text above, so the whole body pages instead
  (`PngPress(capLines = false)`).
- **The tools** live under `~/.zcode/bot-kotlin/tools/carbon/` (`render.mjs`
  + `shiki`, installed by `scripts/install-carbon.nu`, called by the bot
  deploy); node and Chrome are absolute paths (launchd's PATH is narrow).
  The daemon's boot line says whether the designed press or the silicon
  fallback is live.
- **The knob** is `carbon` in `daemon.json`, read once at boot, ON by the
  order (missing/garbage stays ON, loudly); SHADOW/DRY-RUN have no api and
  stay text. Every caller falls back to its text leg when the render or the
  upload fails — the words always arrive.

## 9. A banner turns sideways (7/12)

Some shots are «too wide, one line super wide». The phone viewport is about
1:2.2 (short:long), so a wide image is fitted to the SHORT side: a 6000×300
one-liner displays at roughly 1080×54. The same pixels rotated 90° are fitted
to the LONG side: about 120×2400, around 2.2× bigger type, paid for by turning
the phone to read. Telegram's ceilings (10 000 px sum, 20:1 ratio, 2560-px
long-side store) are rotation-invariant; only the screen axis the long side
rides on changes.

- The rule is one edge step, after the scale ladder and before upload:
  `width / height ≥ 3` turns the finished PNG 90° clockwise (`PngTurn`).
  A 90° transpose is pixel-exact, so silicon, the AWT diff and the Chrome
  card all get it without learning to draw sideways.
- Clockwise means the text reads top-to-bottom; turn the phone
  counter-clockwise (top edge to the left). `PngRender.TURN_RATIO` is the one
  knob.
- The turn replaces the file only when the result is still a legal photo; a
  failed turn leaves the shot upright. The 20:1 cap is rotation-invariant, so
  `PngRender.wrap` remains the only answer past the ceiling.
- Each page is judged on its own dimensions, so an album may mix
  orientations.
