// Time from "the link is back" to a moving picture. node perf/recovery.mjs [base|new|both] [outages in ms] [runs] [udp-blocked]
// Moving means: a frame that the phone made after the outage is drawn, and the next one within 100 ms.
// "udp-blocked" stops only UDP and for good, so it measures the change to TCP instead.
import { openPage } from "./page.mjs";
import { sleep } from "./chrome.mjs";

const [which = "both", outages = "2000,6000,15000", runs = "3", mode = ""] = process.argv.slice(2);

async function trial(version, outageMs, run) {
  const page = await openPage({ version, clip: "720p-keys" });
  await sleep(3000 + run * 370);
  const { chrome, relay } = page;
  if (mode === "udp-blocked") relay.udpBlocked = true;
  else await relay.cut(outageMs);
  const backAt = Date.now();
  let movingMs = null;
  for (let i = 0; i < 400 && movingMs === null; i++) {
    await sleep(50);
    // Over TCP the frames carry another clock, so there any drawn frame counts that arrived after the outage.
    movingMs = await chrome.run(`(() => {
      const d = __probe.drawn, back = ${backAt};
      const first = d.findIndex(([ts, , wall]) => wall > back + ${mode ? 50 : 0} && (ts / 1000 > back || ts / 1000 < 1e12));
      return first >= 0 && d[first + 1] && d[first + 1][2] - d[first][2] < 100 ? d[first][2] - back : null;
    })()`);
  }
  await sleep(1000);
  const result = {
    version, outageMs, movingMs: movingMs === null ? null : Math.round(movingMs),
    sessions: page.demoLog.filter(([, l]) => l.includes("client connected")).length, wsOpened: page.phone.stats.wsOpened
  };
  await page.close();
  return result;
}

for (const outage of outages.split(",").map(Number)) {
  for (const version of which === "both" ? ["base", "new"] : [which]) {
    const all = [];
    for (let i = 0; i < Number(runs); i++) all.push(await trial(version, outage, i));
    const ms = all.map((r) => r.movingMs ?? Infinity).sort((a, b) => a - b);
    console.log(`${version} outage ${outage} ms: moving after ${ms.join(" / ")} ms, median ${ms[ms.length >> 1]}; UDP sessions ${all.map((r) => r.sessions)}, WebSockets ${all.map((r) => r.wsOpened)}`);
  }
}
process.exit(0);
