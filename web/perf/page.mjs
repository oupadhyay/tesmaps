// Opens the built page against `tesmaps-wt-demo --clip` through the relay, and measures inside the page.
import { spawn } from "node:child_process";
import { existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { startChrome, FRAME_CLOCK, sleep } from "./chrome.mjs";
import { startPhone } from "./phone.mjs";
import { Relay } from "./relay.mjs";

const at = (path) => fileURLToPath(new URL(`../${path}`, import.meta.url));
export const DIST = { new: process.env.DIST ?? at("dist"), base: at(".cache/base/dist") };
export const PORTS = { page: 18320, pageServer: 18321, udp: 18310, udpServer: 18311 };
const SERVER = process.env.DEMO ?? at(".cache/target/release/tesmaps-wt-demo");

/** Runs in the page before its own scripts. Works for every version of the page, because it watches browser calls. */
const PROBE = `(() => {
  const p = window.__probe = { arrived: [], decoded: [], drawn: [], frames: [], long: [], touchWrites: [], sent: 0 };
  const wall = () => performance.timeOrigin + performance.now();
  const Chunk = window.EncodedVideoChunk;
  window.EncodedVideoChunk = class extends Chunk { constructor(init) { super(init); p.arrived.push([init.timestamp, performance.now()]); } };
  const Decoder = window.VideoDecoder;
  window.VideoDecoder = class extends Decoder { constructor(init) { super({ ...init, output(f) { p.decoded.push([f.timestamp, performance.now()]); init.output(f); } }); } };
  for (const name of ["texImage2D", "texSubImage2D"]) {
    const original = WebGL2RenderingContext.prototype[name];
    WebGL2RenderingContext.prototype[name] = function (...args) {
      const source = args.at(-1);
      if (source instanceof VideoFrame) p.drawn.push([source.timestamp, performance.now(), wall()]);
      return original.apply(this, args);
    };
  }
  new PerformanceObserver((list) => { for (const e of list.getEntries()) p.long.push([e.startTime, e.duration]); }).observe({ type: "longtask", buffered: true });
})();`;

export async function openPage({ version = "new", clip = "720p", transport = "wt", server = [], inject = "", chromeArgs = [], tcpOnly = false } = {}) {
  if (!existsSync(SERVER)) throw new Error("build the demo server first: CARGO_TARGET_DIR=$PWD/.cache/target cargo build --release -p tesmaps-wt-demo --manifest-path ../native/tesmaps-wt/Cargo.toml");
  const clipPath = at(`.cache/clips/${clip}.clip`);
  const demo = spawn(SERVER, ["--port", String(PORTS.udpServer), "--clip", clipPath, ...server], { stdio: ["ignore", "pipe", "inherit"] });
  const demoLog = [];
  demo.stdout.on("data", (d) => demoLog.push(...String(d).split("\n").filter(Boolean).map((line) => [performance.now(), line])));
  process.once("exit", () => demo.kill("SIGKILL"));
  const phone = startPhone({ port: PORTS.pageServer, dist: DIST[version], clip: clipPath, transport });
  const relay = new Relay().udp(PORTS.udp, PORTS.udpServer).tcp(PORTS.page, PORTS.pageServer);
  relay.udpBlocked = tcpOnly;
  const chrome = await startChrome({ args: chromeArgs });
  await chrome.inject(PROBE + inject);
  await chrome.open(`http://127.0.0.1:${PORTS.page}/#code=TESMAPS1&host=127.0.0.1&port=${PORTS.udp}&audio=bt&video=720p60`);
  await sleep(1500);
  const clock = await chrome.run(FRAME_CLOCK);
  if (Math.abs(clock.hz - 60) > 1) console.warn(`WARNING: the frame clock runs at ${clock.hz.toFixed(1)} Hz, do not trust these numbers`);
  return {
    chrome, relay, phone, demoLog, clock,
    async close() {
      await chrome.close();
      relay.close();
      phone.close();
      demo.kill("SIGTERM");
    }
  };
}
