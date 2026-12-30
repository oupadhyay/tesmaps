// Delay against smoothness of the frame pacer, base and new, on a virtual clock.
//   node perf/pacing.mjs [dev|held-out|curve|quickack] [folder with car logs]
// "quickack" asks what is left when a frame above 16 KB no longer waits 40 ms on the phone for an acknowledgement
// (px-aap 43b1a79). No log exists yet with that change, but some minutes of the drives had no such waits. It compares
// the seconds with and without them: what the page logged there, and a replay of both.
import { build } from "esbuild";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const at = (path) => fileURLToPath(new URL(`../${path}`, import.meta.url));
const REFRESH = 1000 / 60;
const DECODE_MS = 3;

async function load(src, name, capMs) {
  const outfile = at(`.cache/pacing-${name}.mjs`);
  await build({
    stdin: { contents: `export * from "${src}/video/pacer.ts"; export { carLikeSchedule } from "${src}/video/replay.ts";`, resolveDir: at("."), loader: "ts" },
    bundle: true, format: "esm", outfile, logLevel: "error",
    plugins: capMs === undefined ? [] : [{ name: "cap", setup(b) {
      b.onLoad({ filter: /pacer\.ts$/ }, ({ path }) => ({ loader: "ts", contents: readFileSync(path, "utf8").replace(/MAX_TARGET_DELAY_MS = \d+/, `MAX_TARGET_DELAY_MS = ${capMs}`) }));
    } }]
  });
  return import(outfile);
}

function random(seed) {
  let s = seed >>> 0;
  return () => {
    s = (s + 0x6d2b79f5) >>> 0;
    let t = Math.imul(s ^ (s >>> 15), 1 | s);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** Even frames, a few ms of jitter, and pauses of [pauseMs] about every [everyMs]. */
function calm(seconds, seed, jitter, everyMs = Infinity, pauseMs = 0) {
  const rand = random(seed);
  const frames = [];
  let last = 0;
  let pauseAt = everyMs * rand();
  let pauseEnd = 0;
  for (let i = 0; i < seconds * 60; i++) {
    const ts = i * REFRESH;
    let arrives = ts + 4 - jitter * Math.log(1 - rand() * 0.98);
    if (arrives >= pauseAt) {
      pauseEnd = arrives + pauseMs;
      pauseAt = pauseEnd + everyMs * 2 * rand();
    }
    arrives = Math.max(arrives, arrives < pauseEnd ? pauseEnd : 0, last + 0.3);
    last = arrives;
    frames.push({ ts, at: arrives });
  }
  return frames;
}

/** The seconds of a drive with video, from the phone's log. */
function loggedSeconds(file, from, count) {
  return readFileSync(file, "utf8").split("\n").filter((l) => l.includes('"browser_telemetry"')).map((l) => JSON.parse(l).data)
    .filter((d) => d.arrivalGapMs && d.rxFps >= 20 && d.rxFps <= 70).map((d) => ({ fps: d.rxFps, ...d.arrivalGapMs })).slice(from, from + count);
}

/**
 * Seconds at 40 fps or more, by the phone's own gaps in the same 5 s: p95 below 35 ms is a source without the wait,
 * 50 to 70 ms one with it. The window before must be of the same kind, because the pacer looks back 5 s.
 */
function byPhoneWait(file) {
  const lines = readFileSync(file, "utf8").split("\n").filter(Boolean).map((l) => { try { return JSON.parse(l); } catch { return {}; } });
  const page = lines.filter((l) => l.event === "browser_telemetry" && l.data.arrivalGapMs && l.data.rxFps >= 40 && l.data.rxFps <= 70);
  const found = { without: [], with: [] };
  let previous = null;
  for (const sample of lines.filter((l) => l.kind === "sample" && l.sourceFrameGapMs)) {
    const p95 = sample.videoSentFps >= 45 ? sample.sourceFrameGapMs.p95 : NaN;
    const kind = p95 < 35 ? "without" : p95 >= 50 && p95 <= 70 ? "with" : null;
    if (kind && kind === previous) found[kind].push(...page.filter((l) => l.tsMs >= sample.tsMs - 5000 && l.tsMs < sample.tsMs).map((l) => l.data));
    previous = kind;
  }
  return found;
}

/** Frames whose arrival gaps have the logged count, p50, p95 and max in each second. */
function rebuild(seconds, seed) {
  const rand = random(seed);
  const frames = [];
  let last = 0;
  let carried = 0;
  seconds.forEach((s, i) => {
    const start = i * 1000;
    const count = Math.round(s.fps);
    const period = s.fps < 34 ? 2 * REFRESH : REFRESH;
    const slots = Math.floor(1000 / period);
    const longGaps = Math.max(1, count - Math.ceil(count * 0.95) + 1);
    const gaps = [s.max];
    for (let g = 1; g < longGaps; g++) gaps.push(g === longGaps - 1 ? s.p95 : s.p95 + (s.max - s.p95) * 0.3 * rand());
    const free = Math.max(0, 1000 - Math.min(1000, gaps.reduce((a, b) => a + b, 0)));
    const cuts = gaps.map(() => rand()).sort((a, b) => a - b);
    gaps.sort(() => rand() - 0.5);
    const holds = [];
    let t = start;
    gaps.forEach((gap, j) => {
      t += (cuts[j] - (cuts[j - 1] ?? 0)) * free;
      if (gap > period * 1.3) holds.push([t, t + gap - period * 0.5]);
      t += gap;
    });
    const jitter = 1.5 + Math.max(0, period - s.p50) * 2.2;
    for (let k = 0; k < slots; k++) {
      const ts = start + k * period;
      if (rand() < 1 - count / slots) continue;
      let arrives = ts + 4 - jitter * Math.log(1 - rand() * 0.98);
      for (const [from, to] of holds) if (arrives >= from && arrives < to) arrives = to;
      arrives = Math.max(arrives, carried, last + 0.3 + rand() * 1.5);
      last = arrives;
      frames.push({ ts, at: arrives });
    }
    carried = holds.at(-1)?.[1] ?? 0;
  });
  return frames;
}

const quantile = (values, share) => values[Math.min(values.length - 1, Math.floor(values.length * share))];

function play(frames, Pacer, phase) {
  const pacer = new Pacer();
  const drawn = [];
  const arrivedAt = new Map();
  const decoding = [];
  const added = [];
  let next = 0;
  let decoded = 0;
  let busyUntil = 0;
  let sampledAt = 0;
  for (let now = phase; now < frames.at(-1).at + 1500; now += REFRESH) {
    for (;;) {
      const arrival = frames[next]?.at ?? Infinity;
      const picture = decoding[decoded]?.at ?? Infinity;
      if (Math.min(arrival, picture) > now) break;
      if (arrival <= picture) {
        const { ts } = frames[next++];
        pacer.onArrival(ts, arrival);
        busyUntil = Math.max(arrival, busyUntil) + DECODE_MS;
        decoding.push({ ts, at: busyUntil });
        arrivedAt.set(ts, arrival);
      } else {
        const { ts } = decoding[decoded++];
        pacer.push(ts, ts, picture);
      }
    }
    const ts = pacer.next(now, () => {});
    if (ts !== null) drawn.push({ ts, at: now });
    if (now - sampledAt >= 1000) {
      sampledAt = now;
      added.push(pacer.delayMs);
    }
  }
  const wait = drawn.map((d) => d.at - arrivedAt.get(d.ts)).sort((a, b) => a - b);
  const total = drawn.map((d) => d.at - d.ts).sort((a, b) => a - b);
  const steps = drawn.slice(1).map((d, i) => ({ media: d.ts - drawn[i].ts, wall: d.at - drawn[i].at }));
  const minutes = (drawn.at(-1).at - drawn[0].at) / 60_000;
  added.sort((a, b) => a - b);
  return {
    "not drawn %": 100 * (frames.length - drawn.length) / frames.length,
    "pauses/min": steps.filter((s) => s.wall > 100).length / minutes,
    "hitches/min": steps.filter((s) => s.wall - s.media > 25).length / minutes,
    "largest jump": steps.reduce((max, s) => Math.max(max, s.media), 0),
    "bufferDelayMs p50": quantile(added, .5), "p95": quantile(added, .95),
    "arrival to draw p50": quantile(wait, .5), "p95 ": quantile(wait, .95), "mean": wait.reduce((a, b) => a + b, 0) / wait.length,
    "phone to draw p50": quantile(total, .5), "p95  ": quantile(total, .95)
  };
}

const [mode = "dev", logs] = process.argv.slice(2);
const dev = mode === "dev" || mode === "curve";
const seeds = dev ? [1, 2, 3] : [201, 202, 203];
const base = await load(at(".cache/base/src"), "base");
const schedules = {
  "replay.ts, 157 s": (seed) => base.carLikeSchedule(157, seed),
  "calm, jitter 1 ms": (seed) => calm(120, seed, 1),
  "calm, jitter 3 ms": (seed) => calm(120, seed, 3),
  "calm, 60 ms pause per 2 s": (seed) => calm(120, seed, 2, 2000, 60),
  "calm, 80 ms pause per 10 s": (seed) => calm(120, seed, 1, 10_000, 80),
  "calm, 300 ms pause per 20 s": (seed) => calm(120, seed, 2, 20_000, 300)
};
if (logs && existsSync(logs)) {
  // Only the log folders themselves: the folder around them holds other people's work.
  const folders = readdirSync(logs).filter((name) => name.startsWith("tesmaps-logs-")).map((name) => join(logs, name, "telemetry"));
  const file = (part) => folders.flatMap((folder) => readdirSync(folder).filter((f) => f.endsWith(part)).map((f) => join(folder, f)))[0];
  const parts = dev
    ? [["20261227-015622.jsonl", 300, 300], ["20261229-001021.jsonl", 300, 300], ["20261225-064103.jsonl", 0, 240], ["20261229-001021.jsonl", 2000, 400], ["20261229-021832.jsonl", 0, 300]]
    : [["20261227-015622.jsonl", 1200, 700], ["20261227-015622.jsonl", 2900, 1700], ["20261227-050249.jsonl", 1500, 1500], ["20261229-001021.jsonl", 600, 1300], ["20261229-001021.jsonl", 4500, 1500]];
  for (const [part, from, count] of parts) {
    const path = file(part);
    if (!path) continue;
    const name = `drive ${part.slice(4, 13)}, s ${from}+${count}`;
    schedules[name] = (seed) => rebuild(loggedSeconds(path, from, count), seed);
  }
}
if (mode === "quickack") {
  for (const name of Object.keys(schedules)) delete schedules[name];
  const drives = ["20261225-064103.jsonl", "20261227-015622.jsonl", "20261227-050249.jsonl", "20261229-001021.jsonl"];
  const paths = readdirSync(logs).filter((name) => name.startsWith("tesmaps-logs-")).flatMap((name) => readdirSync(join(logs, name, "telemetry")).map((f) => join(logs, name, "telemetry", f)));
  const all = { with: [], without: [] };
  // Another log folder can hold copies of the same drives.
  for (const path of drives.map((d) => paths.find((f) => f.endsWith(d))).filter(Boolean)) {
    const found = byPhoneWait(path);
    for (const kind of ["with", "without"]) all[kind].push(...found[kind]);
  }
  for (const [kind, seconds] of Object.entries(all)) {
    const logged = seconds.map((d) => d.bufferDelayMs).sort((a, b) => a - b);
    const part = seconds.slice(0, 1200);
    schedules[`${kind} the phone's wait: ${seconds.length} s, the page logged bufferDelayMs p50 ${quantile(logged, .5)}, p95 ${quantile(logged, .95)}; replay of ${part.length} s`] =
      (seed) => rebuild(part.map((d) => ({ fps: d.rxFps, ...d.arrivalGapMs })), seed);
  }
}
const versions = { base: base.FramePacer };
if (mode === "curve") for (const cap of [0, 8, 17, 25, 33, 42, 50, 67, 80]) versions[`new, cap ${cap}`] = (await load(at("src"), `cap${cap}`, cap)).FramePacer;
else versions.new = (await load(at("src"), "new")).FramePacer;

for (const [name, make] of Object.entries(schedules)) {
  const runs = seeds.flatMap((seed) => [0, 5, 11].map((phase) => [make(seed).map((f) => ({ ts: f.ts * 1.0005, at: f.at + f.ts * 0.0005 })), phase]));
  const rows = {};
  for (const [version, Pacer] of Object.entries(versions)) {
    const results = runs.map(([frames, phase]) => play(frames, Pacer, phase));
    rows[version] = Object.fromEntries(Object.keys(results[0]).map((key) => {
      const values = results.map((r) => r[key]);
      return [key, Math.round((key === "largest jump" ? Math.max(...values) : values.reduce((a, b) => a + b, 0) / values.length) * 100) / 100];
    }));
  }
  console.log(`\n${name}`);
  for (const [version, row] of Object.entries(rows)) console.log(`  ${version.padEnd(12)}${Object.entries(row).map(([k, v]) => `${k.trim()} ${v}`).join(" | ")}`);
}
