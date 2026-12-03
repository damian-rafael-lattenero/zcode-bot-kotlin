// render.mjs — the carbon card's edge: Shiki highlights the code blocks,
// headless Chrome paints the designed HTML, CDP returns the exact PNG.
//
// usage: node render.mjs <chrome> <card.html> <out.png> [scale]
// exit 0 = the PNG exists; anything else = no image (the daemon falls back).
//
// The HTML is the bot's own (CarbonHtml): sane CSS, no scripts, file:// only.
// The placeholders (`<pre class="carbon-src" data-lang="…">`) become Shiki's
// highlighted HTML; the newlines between line spans are removed so
// `display:block` owns the line breaks (and the CSS counters the gutter).

import { spawn } from "node:child_process";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { codeToHtml } from "shiki";

const THEME = "one-dark-pro";
const ALIASES = {
  nu: "bash", nushell: "bash", sh: "bash", shell: "bash", zsh: "bash",
  kt: "kotlin", kts: "kotlin", yml: "yaml", md: "markdown", ts: "typescript",
};
const PLACEHOLDER = /<pre class="carbon-src" data-lang="([^"]*)">([\s\S]*?)<\/pre>/g;

function fail(message) {
  console.error(`carbon: ${message}`);
  process.exit(1);
}

function decode(html) {
  return html
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&amp;/g, "&");
}

async function highlight(html) {
  const blocks = [...html.matchAll(PLACEHOLDER)];
  let out = html;
  for (const block of blocks) {
    const lang = ALIASES[block[1]] || block[1] || "text";
    const code = decode(block[2]);
    let rendered;
    try {
      rendered = await codeToHtml(code, { lang, theme: THEME });
    } catch {
      rendered = await codeToHtml(code, { lang: "text", theme: THEME });
    }
    rendered = rendered.replaceAll('</span>\n<span class="line">', '</span><span class="line">');
    rendered = rendered.replace(/\n<\/code>/, "</code>");
    out = out.replace(block[0], rendered);
  }
  return out;
}

class Cdp {
  constructor(url) {
    this.ws = new WebSocket(url);
    this.seq = 0;
    this.pending = new Map();
  }

  async open() {
    await new Promise((resolve, reject) => {
      this.ws.onopen = resolve;
      this.ws.onerror = () => reject(new Error("cdp socket failed"));
    });
    this.ws.onmessage = (event) => {
      const message = JSON.parse(event.data);
      const waiter = message.id ? this.pending.get(message.id) : null;
      if (!waiter) return;
      this.pending.delete(message.id);
      if (message.error) waiter.reject(new Error(JSON.stringify(message.error)));
      else waiter.resolve(message.result);
    };
  }

  send(method, params = {}, sessionId) {
    return new Promise((resolve, reject) => {
      const id = ++this.seq;
      this.pending.set(id, { resolve, reject });
      this.ws.send(JSON.stringify({ id, method, params, sessionId }));
    });
  }
}

function startChrome(chromePath) {
  return new Promise(async (resolve, reject) => {
    const profile = await mkdtemp(join(tmpdir(), "carbon-chrome-"));
    const child = spawn(chromePath, [
      "--headless=new", "--disable-gpu", "--hide-scrollbars", "--no-first-run",
      "--no-default-browser-check", "--disable-extensions", "--mute-audio",
      "--remote-debugging-port=0", `--user-data-dir=${profile}`, "about:blank",
    ], { stdio: ["ignore", "ignore", "pipe"] });
    let buffer = "";
    const timer = setTimeout(() => reject(new Error("chrome devtools timeout")), 15000);
    child.stderr.on("data", (chunk) => {
      buffer += chunk.toString();
      const found = buffer.match(/DevTools listening on (ws:\/\/\S+)/);
      if (found) {
        clearTimeout(timer);
        resolve({ child, profile, wsUrl: found[1] });
      }
    });
    child.on("exit", (code) => {
      clearTimeout(timer);
      reject(new Error(`chrome exited ${code}`));
    });
  });
}

async function render(chromePath, html, outPath, scale) {
  const { child, profile, wsUrl } = await startChrome(chromePath);
  const kill = () => {
    try { child.kill("SIGKILL"); } catch { /* already gone */ }
  };
  process.on("SIGTERM", () => { kill(); process.exit(1); });
  process.on("SIGINT", () => { kill(); process.exit(1); });
  const cdp = new Cdp(wsUrl);
  try {
    await cdp.open();
    const { targetId } = await cdp.send("Target.createTarget", { url: "about:blank" });
    const { sessionId } = await cdp.send("Target.attachToTarget", { targetId, flatten: true });
    await cdp.send("Page.enable", {}, sessionId);
    await cdp.send("Page.navigate", { url: `file://${html}` }, sessionId);
    for (let attempt = 0; attempt < 400; attempt++) {
      const state = await cdp.send("Runtime.evaluate", {
        expression: "document.readyState", returnByValue: true,
      }, sessionId);
      if (state.result.value === "complete") break;
      await new Promise((wait) => setTimeout(wait, 25));
    }
    await cdp.send("Runtime.evaluate", {
      expression: "document.fonts.ready.then(() => true)", awaitPromise: true,
    }, sessionId);
    const metrics = await cdp.send("Runtime.evaluate", {
      expression: "(() => ({ w: Math.ceil(document.body.scrollWidth), h: Math.ceil(document.body.scrollHeight) }))()",
      returnByValue: true,
    }, sessionId);
    const { w, h } = metrics.result.value;
    await cdp.send("Emulation.setDeviceMetricsOverride", {
      width: w, height: h, deviceScaleFactor: scale, mobile: false,
    }, sessionId);
    const shot = await cdp.send("Page.captureScreenshot", {
      format: "png", captureBeyondViewport: true, fromSurface: true,
    }, sessionId);
    await writeFile(outPath, Buffer.from(shot.data, "base64"));
  } finally {
    try { cdp.ws.close(); } catch { /* already closed */ }
    kill();
    await rm(profile, { recursive: true, force: true }).catch(() => {});
  }
}

const [chromePath, htmlPath, outPath, scaleArg] = process.argv.slice(2);
if (!chromePath || !htmlPath || !outPath) fail("usage: render.mjs <chrome> <html> <png> [scale]");

try {
  const html = await readFile(htmlPath, "utf8");
  const highlighted = await highlight(html);
  const page = `${htmlPath}.hl.html`;
  await writeFile(page, highlighted);
  await render(chromePath, page, outPath, Number(scaleArg || 2));
  await rm(page, { force: true }).catch(() => {});
  console.log(`carbon: rendered ${outPath}`);
} catch (error) {
  await rm(`${htmlPath}.hl.html`, { force: true }).catch(() => {});
  fail(error?.message ?? String(error));
}
