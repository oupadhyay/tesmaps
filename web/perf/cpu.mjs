// Work of the page's own code for each video frame, without the browser: parse the stream, read the header, plan the
// drawing. node --expose-gc perf/cpu.mjs [pairs]     Compares .cache/base (see README.md) with this tree, in turns.
import { build } from "esbuild";
import { fileURLToPath } from "node:url";
import { quantile } from "./chrome.mjs";

const at = (path) => fileURLToPath(new URL(`../${path}`, import.meta.url));
const FRAMES = 6000; // 100 s at 60 fps, so the pacer's window of 5 s is full nearly all the time
const CHUNK = 8192; // the demo server's stream arrives in chunks of a few KB

async function load(src, name) {
  const outfile = at(`.cache/cpu-${name}.mjs`);
  await build({
    stdin: { contents: `export * from "${src}/protocol/wire.ts"; export * from "${src}/video/pacer.ts"; export * from "${src}/video/smoothness.ts";`, resolveDir: at("."), loader: "ts" },
    bundle: true, format: "esm", outfile, logLevel: "error"
  });
  return import(`${outfile}?${Date.now()}`);
}

function stream(lib) {
  const parts = [];
  for (let i = 0; i < FRAMES; i++) {
    const size = 6000 + ((i * 7919) % 13_000); // 12.5 KB on average = 6 Mbit/s
    parts.push(lib.encodeVideoStreamFrame({ flags: 0, seq: i, timestampUs: BigInt(i * 16_667), width: 1280, height: 720, data: new Uint8Array(size) }));
  }
  const all = Buffer.concat(parts);
  const chunks = [];
  for (let k = 0; k < all.length; k += CHUNK) chunks.push(Uint8Array.from(all.subarray(k, k + CHUNK)));
  return chunks;
}

function run(lib, chunks, countBytes) {
  const parser = new lib.VideoStreamParser();
  const pacer = new lib.FramePacer();
  const meter = new lib.SmoothnessMeter();
  let now = 0;
  let parsed = 0;
  let drawn = 0;
  const memory = () => { const m = process.memoryUsage(); return m.heapUsed + m.arrayBuffers; };
  globalThis.gc?.();
  let bytes = 0;
  let last = memory();
  const start = process.cpuUsage();
  for (const chunk of chunks) {
    parser.push(chunk, (payload) => {
      const packet = lib.decodeVideoPacket(payload);
      const ts = Number(packet.timestampUs) / 1000;
      now = ts + (parsed * 7) % 11; // a few ms of jitter
      meter.onArrival(packet.seq, ts, now);
      pacer.onArrival(ts, now);
      pacer.push(parsed, ts, now);
      const frame = pacer.next(now + 8, () => {});
      if (frame !== null) { drawn++; meter.onDraw(ts, now + 8); }
      if (++parsed % 20 === 0 && countBytes) {
        const used = memory();
        if (used > last) bytes += used - last; // a collection in between makes this too small, never too large
        last = used;
      }
    });
  }
  const used = process.cpuUsage(start);
  if (parsed !== FRAMES) throw new Error(`parsed ${parsed}`);
  return countBytes ? Math.round(bytes / FRAMES) : { nsPerFrame: Math.round((used.user + used.system) * 1000 / FRAMES), drawn };
}

const libs = { base: await load(at(".cache/base/src"), "base"), new: await load(at("src"), "new") };
const chunks = stream(libs.new);
const results = { base: [], new: [] };
for (let i = 0; i < 2; i++) for (const lib of Object.values(libs)) run(lib, chunks); // warm up
for (let i = 0; i < Number(process.argv[2] ?? 9); i++) for (const name of ["base", "new"]) results[name].push({ ...run(libs[name], chunks, false), bytesPerFrame: run(libs[name], chunks, true) });
for (const [name, runs] of Object.entries(results)) {
  const ns = runs.map((r) => r.nsPerFrame);
  console.log(`${name.padEnd(4)} ${quantile(ns, .5)} ns per frame (${Math.min(...ns)} to ${Math.max(...ns)}), ${quantile(runs.map((r) => r.bytesPerFrame), .5)} bytes per frame allocated, ${runs[0].drawn} drawn`);
}
