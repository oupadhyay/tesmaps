#!/usr/bin/env node
/**
 * This Mac as the car: opens the page in its own Chrome, touches the map, and writes down each picture that is drawn.
 *
 *   node car.mjs --phone [--seconds 60] [--move|--still] [--headed]    the page that the phone serves
 *   node car.mjs --url http://localhost:18530/#code=... --seconds 60   any other page
 *
 *   --relay 18520:18530   with --phone: reach the phone through relay.py on these UDP and TCP ports, see ab.py outage
 *   --move    pans and pinches the map in a fixed pattern (default with --phone). --still touches nothing
 *   --taps    taps now and then to measure touches (used by e2e.py)
 *   --size 1920x1080   --out <file>.json   --wait-for-go  (starts to measure when a line arrives on stdin)
 *
 * --phone reads the pairing code from the app on the phone over USB, keeps it in memory and never prints it. The page
 * runs in a private window of a throwaway profile, so nothing stays on this disk.
 *
 * It measures from outside the page: a hook sees which decoded picture is given to the canvas, and when. So the same
 * numbers come out for every version of the page. No dependencies; needs Google Chrome and Node 22 or newer.
 */
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { X509Certificate } from "node:crypto";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";

const CHROME = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const APP = "com.tesmaps.app";
const args = process.argv.slice(2);
const has = (name) => args.includes(name);
const option = (name, fallback) => (has(name) ? args[args.indexOf(name) + 1] : fallback);
const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const fail = (text) => {
  console.error(`ERROR: ${text}`);
  process.exit(1);
};

/** Runs in the page before its own scripts. Times are wall-clock ms with fractions. */
function probe() {
  const now = () => performance.timeOrigin + performance.now();
  const car = (window.__car = { draws: [], downs: [], arrivals: 0 });
  const wrap = (type, name) => {
    const original = type?.prototype?.[name];
    if (!original) return;
    type.prototype[name] = function (...values) {
      for (const value of values) {
        if (value instanceof VideoFrame) {
          car.draws.push([value.timestamp, now()]);
          break;
        }
      }
      return original.apply(this, values);
    };
  };
  for (const name of ["texImage2D", "texSubImage2D"]) {
    wrap(globalThis.WebGL2RenderingContext, name);
    wrap(globalThis.WebGLRenderingContext, name);
  }
  wrap(globalThis.CanvasRenderingContext2D, "drawImage");
  wrap(globalThis.OffscreenCanvasRenderingContext2D, "drawImage");
  addEventListener("pointerdown", () => car.downs.push(now()), true);
}

/** What the page needs to reach the phone. Never printed: it holds the pairing code. */
function phonePage() {
  const adb = (...command) => execFileSync("adb", ["-d", ...command], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] });
  let prefs, name;
  try {
    prefs = adb("shell", `run-as ${APP} cat shared_prefs/tesmaps_phase0_prefs.xml`);
    name = new X509Certificate(adb("shell", `run-as ${APP} cat files/tls/fullchain.pem`)).subjectAltName?.match(/DNS:([^,\s]+)/)?.[1];
  } catch {
    fail("Could not read the app's settings over USB. Is the phone connected and unlocked?");
  }
  const text = (key) => prefs.match(new RegExp(`name="${key}">([^<]*)<`))?.[1];
  const code = text("pairing_code");
  const host = text("virtual_ip") ?? "169.254.77.1";
  if (!code || !name) fail("The app has no pairing code or no web certificate.");
  if (spawnSync("nc", ["-z", "-G", "3", host, "8443"]).status !== 0) {
    fail(
      "This Mac does not reach the app's page server. Is it started ('Start streaming')? Is this Mac on the same Wi-Fi or on\n" +
        "the phone's hotspot? If both are so, add the route (asks for your password; it is gone after a restart):\n" +
        `  sudo route -n add -host ${host} "$(adb -d shell ip -4 -o addr show | grep -E ' (wlan|ap_br|swlan)' | head -1 | awk '{print $4}' | cut -d/ -f1)"`
    );
  }
  const page = `https://${name}:8443/#code=${code}&host=${host}`;
  if (!has("--relay")) return { url: page, rules: [`MAP ${name} ${host}`] };
  const [udp, tcp] = option("--relay").split(":");
  return { url: `${page}&port=${udp}`, rules: [`MAP ${name}:8443 127.0.0.1:${tcp}`, `MAP ${host} 127.0.0.1`] };
}

class Chrome {
  static async start({ headed, size, rules }) {
    const profile = mkdtempSync(join(tmpdir(), "tesmaps-car-"));
    const flags = [
      `--user-data-dir=${profile}`, "--remote-debugging-port=0", "--no-first-run", "--no-default-browser-check",
      "--disable-background-timer-throttling", "--disable-renderer-backgrounding", "--disable-backgrounding-occluded-windows",
      "--disable-sync", "--disable-component-update", "--mute-audio", `--window-size=${size.join(",")}`,
      ...(headed ? [] : ["--headless=new"]),
      ...(rules.length ? [`--host-resolver-rules=${rules.join(",")}`] : []),
      "about:blank"
    ];
    const process = spawn(CHROME, flags, { stdio: "ignore" });
    const portFile = join(profile, "DevToolsActivePort");
    for (let i = 0; i < 100 && !existsSync(portFile); i++) await sleep(100);
    if (!existsSync(portFile)) fail("Chrome did not start");
    await sleep(100);
    const [port, path] = readFileSync(portFile, "utf8").split("\n");
    const socket = new WebSocket(`ws://127.0.0.1:${port}${path}`);
    await new Promise((open, bad) => {
      socket.onopen = open;
      socket.onerror = () => bad(new Error("no DevTools connection"));
    });
    return new Chrome(process, profile, socket);
  }

  constructor(process, profile, socket) {
    Object.assign(this, { process, profile, socket, next: 1, waiting: new Map(), session: undefined });
    socket.onmessage = ({ data }) => {
      const message = JSON.parse(data);
      const answer = this.waiting.get(message.id);
      if (!answer) return;
      this.waiting.delete(message.id);
      // The text of an error never holds the page's address.
      if (message.error) answer.reject(new Error(`${answer.method}: ${message.error.message}`));
      else answer.resolve(message.result);
    };
  }

  send(method, params = {}, session = this.session) {
    const id = this.next++;
    return new Promise((resolve, reject) => {
      this.waiting.set(id, { resolve, reject, method });
      this.socket.send(JSON.stringify({ id, method, params, ...(session ? { sessionId: session } : {}) }));
    });
  }

  async open(url, size) {
    const { browserContextId } = await this.send("Target.createBrowserContext"); // A private window: storage in memory.
    const { targetId } = await this.send("Target.createTarget", { url: "about:blank", browserContextId, width: size[0], height: size[1] });
    this.session = (await this.send("Target.attachToTarget", { targetId, flatten: true })).sessionId;
    await this.send("Page.enable");
    await this.send("Page.addScriptToEvaluateOnNewDocument", { source: `(${probe})()` });
    await this.send("Emulation.setDeviceMetricsOverride", { width: size[0], height: size[1], deviceScaleFactor: 1, mobile: false });
    await this.send("Emulation.setTouchEmulationEnabled", { enabled: true, maxTouchPoints: 10 });
    const { errorText } = await this.send("Page.navigate", { url });
    if (errorText) throw new Error(`The page did not load: ${errorText}`);
  }

  async evaluate(expression) {
    const { result, exceptionDetails } = await this.send("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true });
    if (exceptionDetails) throw new Error(`in the page: ${exceptionDetails.text}`);
    return result.value;
  }

  touch(type, ...points) {
    return this.send("Input.dispatchTouchEvent", { type, touchPoints: points.map(([x, y], id) => ({ x: Math.round(x), y: Math.round(y), id })) });
  }

  /** CPU seconds so far, by kind of process. */
  async cpu() {
    const { processInfo } = await this.send("SystemInfo.getProcessInfo", {}, null);
    const sum = {};
    for (const { type, cpuTime } of processInfo) sum[type] = (sum[type] ?? 0) + cpuTime;
    return sum;
  }

  async stop() {
    const gone = new Promise((done) => this.process.once("exit", done));
    await Promise.race([this.send("Browser.close", {}, null).catch(() => {}), sleep(2000)]);
    await Promise.race([gone, sleep(3000)]);
    this.process.kill("SIGKILL");
    rmSync(this.profile, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  }
}

/** The same path every time: drag left and right, and every fourth round pinch out and in. Ends without a flick. */
async function moveMap(chrome, [width, height], until) {
  for (let round = 0; Date.now() < until; round++) {
    const side = round % 2 ? -1 : 1;
    const pinch = round % 8 === 6 ? 1 : round % 8 === 7 ? -1 : 0;
    const at = (share) => {
      const bend = Math.cos(Math.PI * share); // 1 to -1, slow at both ends
      if (pinch) {
        const apart = width * (0.12 - 0.06 * bend * pinch);
        return [[width * 0.6 - apart, height * 0.5], [width * 0.6 + apart, height * 0.5]];
      }
      return [[width * (0.62 - 0.2 * side * bend), height * (0.5 + 0.1 * Math.sin(2 * Math.PI * share))]];
    };
    const start = performance.now();
    await chrome.touch("touchStart", ...at(0));
    for (let share = 0; share < 1; share = (performance.now() - start) / 3000) {
      await chrome.touch("touchMove", ...at(share));
      await sleep(15);
    }
    await sleep(120);
    await chrome.touch("touchEnd");
    await sleep(60);
  }
}

async function tap(chrome, [width, height], until) {
  for (let i = 0; Date.now() < until; i++) {
    await chrome.touch("touchStart", [width * (0.3 + 0.05 * (i % 8)), height * 0.5]);
    await sleep(30);
    await chrome.touch("touchEnd");
    await sleep(620 + ((i * 137) % 300)); // not in step with the radio's pauses
  }
}

function summary(draws, seconds) {
  const gaps = draws.slice(1).map(([, at], i) => at - draws[i][1]).sort((a, b) => a - b);
  // The phone's clock is another one, so 'late' counts from the quickest picture of the run.
  const ages = draws.map(([ts, at]) => at - ts / 1000);
  const fastest = Math.min(...ages);
  const late = ages.map((age) => age - fastest).sort((a, b) => a - b);
  const at = (values, share) => Math.round((values[Math.min(values.length - 1, Math.floor(values.length * share))] ?? NaN) * 10) / 10;
  return {
    drawnFps: Math.round((draws.length / seconds) * 10) / 10,
    gapP50: at(gaps, 0.5), gapP95: at(gaps, 0.95), gapP99: at(gaps, 0.99), gapMax: at(gaps, 1),
    gapsOver200: gaps.filter((gap) => gap > 200).length,
    lateP50: at(late, 0.5), lateP95: at(late, 0.95), lateP99: at(late, 0.99)
  };
}

const size = option("--size", "1920x1080").split("x").map(Number);
const seconds = Number(option("--seconds", "60"));
const phone = has("--phone");
const page = phone ? phonePage() : { url: option("--url") ?? fail("Give --phone or --url"), rules: [] };
if (has("--map")) page.rules = option("--map").split(",").map((pair) => `MAP ${pair.replace("=", " ")}`);
const chrome = await Chrome.start({ headed: has("--headed"), size, rules: page.rules });
let stopping = false;
const quit = async (code) => {
  if (stopping) return;
  stopping = true;
  await chrome.stop();
  process.exit(code);
};
process.on("SIGINT", () => quit(130));
process.on("SIGTERM", () => quit(143));
try {
  await chrome.open(page.url, size);
  // Steady means that pictures keep coming for a second.
  let count = 0;
  for (let tries = 0, before = -1; ; tries++) {
    count = await chrome.evaluate("window.__car?.draws.length ?? 0");
    if (count > 5 && before > 0 && count > before) break;
    if (tries > 45) throw new Error("No moving picture within 45 s");
    before = count;
    if (tries && phone) await moveMap(chrome, size, Date.now() + 100); // A still map sends nothing.
    await sleep(1000);
  }
  console.log(JSON.stringify({ event: "playing" }));
  if (has("--wait-for-go")) await new Promise((go) => createInterface({ input: process.stdin }).once("line", go));

  const before = await chrome.cpu();
  await chrome.evaluate("window.__car.draws.length = 0; window.__car.downs.length = 0");
  const startMs = Date.now();
  const until = startMs + seconds * 1000;
  // Asks for a new keyframe n times while the map moves. Each one restarts Android Auto's video, so gapMax shows if one of them hangs.
  const keyframes = Number(option("--keyframes", "0"));
  let asked = 0;
  const asking = keyframes && setInterval(async () => {
    if (asked >= keyframes) return clearInterval(asking);
    if (await chrome.evaluate(`(() => { const b = [...document.querySelectorAll("button")].find((b) => /refresh/i.test(b.id + b.className + b.textContent)); b?.click(); return !!b; })()`)) asked++;
  }, (seconds * 1000) / (keyframes + 2));
  if (has("--taps")) await tap(chrome, size, until);
  else if (has("--move") || (phone && !has("--still"))) await moveMap(chrome, size, until);
  await sleep(Math.max(0, until - Date.now()));
  const after = await chrome.cpu();
  const { draws, downs } = await chrome.evaluate("({ draws: window.__car.draws, downs: window.__car.downs })");
  const spent = (Date.now() - startMs) / 1000;
  const result = {
    startMs, seconds: spent, ...summary(draws, spent),
    cpuMsPerSecond: Object.fromEntries(Object.entries(after).map(([k, v]) => [k, Math.round(((v - (before[k] ?? 0)) / spent) * 1000)])),
    ...(keyframes ? { keyframesAsked: asked } : {}), draws, downs
  };
  const out = option("--out");
  if (out) {
    mkdirSync(join(out, ".."), { recursive: true });
    writeFileSync(out, JSON.stringify(result));
  }
  const { draws: _, downs: __, ...short } = result;
  console.log(JSON.stringify({ event: "done", ...short }));
  await quit(0);
} catch (error) {
  console.error(`ERROR: ${error.message}`);
  await quit(1);
}
