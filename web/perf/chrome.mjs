// Starts a headless Chrome of its own and talks to it over the DevTools protocol.
import { spawn } from "node:child_process";
import { mkdtempSync, rmSync, readFileSync, existsSync, mkdirSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const CHROME = process.env.CHROME ?? "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const CACHE = fileURLToPath(new URL("../.cache/", import.meta.url));

export const sleep = (ms) => new Promise((done) => setTimeout(done, ms));

async function connect(url) {
  const socket = new WebSocket(url);
  await new Promise((done) => socket.addEventListener("open", done, { once: true }));
  let id = 0;
  const waiting = new Map();
  socket.addEventListener("message", (event) => {
    const msg = JSON.parse(event.data);
    if (!waiting.has(msg.id)) return;
    const { done, fail } = waiting.get(msg.id);
    waiting.delete(msg.id);
    if (msg.error) fail(new Error(msg.error.message));
    else done(msg.result);
  });
  return (method, params = {}) => new Promise((done, fail) => {
    waiting.set(++id, { done, fail });
    socket.send(JSON.stringify({ id, method, params }));
  });
}

export async function startChrome({ args = [], width = 1280, height = 720 } = {}) {
  mkdirSync(CACHE, { recursive: true });
  const profile = mkdtempSync(join(CACHE, "chrome-"));
  const child = spawn(CHROME, [
    "--headless=new", "--remote-debugging-port=0", `--user-data-dir=${profile}`, "--no-first-run", "--mute-audio",
    "--disable-background-networking", "--disable-component-update", "--disable-default-apps", "--disable-sync",
    "--disable-background-timer-throttling", "--disable-renderer-backgrounding", "--disable-backgrounding-occluded-windows",
    `--window-size=${width},${height}`, "--force-device-scale-factor=1", ...args, "about:blank"
  ], { stdio: "ignore" });
  const kill = async () => {
    child.kill("SIGTERM");
    await Promise.race([new Promise((done) => child.once("exit", done)), sleep(3000)]);
    child.kill("SIGKILL");
    await sleep(200);
    rmSync(profile, { recursive: true, force: true, maxRetries: 5 });
  };
  process.once("exit", () => child.kill("SIGKILL"));
  const portFile = join(profile, "DevToolsActivePort");
  for (let i = 0; i < 100 && !existsSync(portFile); i++) await sleep(100);
  const [port, browserPath] = readFileSync(portFile, "utf8").split("\n");
  const pages = await (await fetch(`http://127.0.0.1:${port}/json`)).json();
  const send = await connect(pages.find((p) => p.type === "page").webSocketDebuggerUrl);
  const sendToBrowser = await connect(`ws://127.0.0.1:${port}${browserPath}`);
  await send("Page.enable");
  await send("Runtime.enable");
  return {
    send,
    /** Runs before any script of the next pages. */
    inject: (source) => send("Page.addScriptToEvaluateOnNewDocument", { source }),
    open: (url) => send("Page.navigate", { url }),
    async run(expression) {
      const { result, exceptionDetails } = await send("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true });
      if (exceptionDetails) throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text);
      return result.value;
    },
    /** CPU seconds of each kind of Chrome process so far. */
    async cpu() {
      const { processInfo } = await sendToBrowser("SystemInfo.getProcessInfo");
      const sums = { browser: 0, renderer: 0, GPU: 0, other: 0 };
      for (const p of processInfo) sums[p.type in sums ? p.type : "other"] += p.cpuTime;
      return sums;
    },
    close: kill
  };
}

/** Headless Chrome can run its frame clock at another rate than a screen. Numbers count only near 60 Hz. */
export const FRAME_CLOCK = `new Promise((done) => {
  const at = [];
  const tick = (t) => { at.push(t); if (at.length < 121) requestAnimationFrame(tick); else {
    const gaps = at.slice(1).map((v, i) => v - at[i]).sort((a, b) => a - b);
    done({ hz: 120000 / (at[120] - at[0]), p50: gaps[60], p95: gaps[114], max: gaps[119] });
  } };
  requestAnimationFrame(tick);
})`;

export const quantile = (values, share) => {
  const sorted = [...values].sort((a, b) => a - b);
  return sorted.length ? Math.round(sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * share))] * 10) / 10 : null;
};
