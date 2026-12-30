// Delay, smoothness and CPU of the page while it plays. node perf/stream.mjs [base|new|both] [calm|bursts] [720p|1080p] [seconds] [pairs]
// "bursts" holds the video for 45 ms about three times a second: with the frame distance, the 60 ms gaps of the car logs.
import { openPage } from "./page.mjs";
import { quantile, sleep } from "./chrome.mjs";

const [which = "both", link = "calm", clip = "720p", seconds = "20", pairs = "1"] = process.argv.slice(2);

/** The same pauses in every run. */
function pauses(seed) {
  let s = seed;
  return () => ((s = (s * 16807) % 2147483647) / 2147483647);
}

async function measure(version) {
  const page = await openPage({ version, clip });
  if (process.env.THROTTLE) await page.chrome.send("Emulation.setCPUThrottlingRate", { rate: Number(process.env.THROTTLE) });
  let on = true;
  if (link === "bursts") {
    const rand = pauses(7);
    (async () => { while (on) { await sleep(150 + rand() * 360); page.relay.hold(45); } })();
  }
  await sleep(6000);
  const metrics = async () => Object.fromEntries((await page.chrome.send("Performance.getMetrics")).metrics.map((m) => [m.name, m.value]));
  await page.chrome.send("Performance.enable");
  await page.chrome.run("for (const k in __probe) if (Array.isArray(__probe[k])) __probe[k].length = 0");
  const before = { ...(await metrics()), ...(await page.chrome.cpu()) };
  await sleep(Number(seconds) * 1000);
  const after = { ...(await metrics()), ...(await page.chrome.cpu()) };
  const p = await page.chrome.run("__probe");
  on = false;
  await page.close();

  const arrivedAt = new Map(p.arrived);
  const decodedAt = new Map(p.decoded);
  const steps = p.drawn.slice(1).map((d, i) => ({ media: (d[0] - p.drawn[i][0]) / 1000, wall: d[1] - p.drawn[i][1] })).filter((s) => s.media > 0);
  const wait = p.drawn.filter((d) => arrivedAt.has(d[0])).map((d) => d[1] - arrivedAt.get(d[0]));
  const frames = p.drawn.length;
  const perFrame = (name, scale) => Math.round((after[name] - before[name]) * scale / frames * 100) / 100;
  return {
    version, hz: Math.round(page.clock.hz * 10) / 10, arrived: p.arrived.length, drawn: frames,
    waitMsP50: quantile(wait, .5), waitMsP95: quantile(wait, .95),
    phoneToDrawMsP50: quantile(p.drawn.map((d) => d[2] - d[0] / 1000), .5), phoneToDrawMsP95: quantile(p.drawn.map((d) => d[2] - d[0] / 1000), .95),
    decodeMsP50: quantile(p.drawn.filter((d) => decodedAt.has(d[0])).map((d) => decodedAt.get(d[0]) - arrivedAt.get(d[0])), .5),
    hitchesPerMin: Math.round(steps.filter((s) => s.wall - s.media > 25).length * 60 / Number(seconds)),
    pausesPerMin: Math.round(steps.filter((s) => s.wall > 100).length * 60 / Number(seconds)),
    largestJumpMs: Math.round(Math.max(...steps.map((s) => s.media))),
    longTasks: p.long.length,
    pageCpuUsPerFrame: perFrame("renderer", 1e6), gpuCpuUsPerFrame: perFrame("GPU", 1e6),
    taskUsPerFrame: perFrame("TaskDuration", 1e6), scriptUsPerFrame: perFrame("ScriptDuration", 1e6),
    layoutsPerFrame: perFrame("LayoutCount", 1), stylesPerFrame: perFrame("RecalcStyleCount", 1)
  };
}

const results = { base: [], new: [] };
for (let i = 0; i < Number(pairs); i++) {
  for (const version of which === "both" ? ["base", "new"] : [which]) {
    const result = await measure(version);
    results[version].push(result);
    console.log(JSON.stringify(result));
  }
}
if (Number(pairs) > 1) {
  for (const [version, runs] of Object.entries(results)) {
    if (runs.length) console.log(version, "median of", runs.length, JSON.stringify(Object.fromEntries(Object.keys(runs[0]).slice(2).map((k) => [k, quantile(runs.map((r) => r[k]), .5)]))));
  }
}
process.exit(0);
