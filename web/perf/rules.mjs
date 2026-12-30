// Rules that faster recovery must not break, in a real browser. node perf/rules.mjs
//   still     a picture that does not change for 25 s keeps its connection (video comes from the demo for 3 s only)
//   replaced  a second page takes the stream once, and the first one does not take it back
//   blocked   UDP stops for good: the page moves to TCP and stays there
//   tcp       TCP selected in the app: an outage of 6 s ends with a moving picture
import { openPage, PORTS } from "./page.mjs";
import { startChrome, sleep } from "./chrome.mjs";

const connections = (page) => page.demoLog.filter(([, line]) => line.includes("client connected")).length;
const drawn = (chrome) => chrome.run("__probe.drawn.length");
let failed = 0;
function report(name, ok, detail) {
  if (!ok) failed++;
  console.log(`${ok ? "ok    " : "FAILED"} ${name}: ${detail}`);
}

{
  const page = await openPage({ server: ["--still-after", "180"] });
  await sleep(25_000);
  report("still", connections(page) === 1 && page.phone.stats.wsOpened === 0, `${connections(page)} UDP connection(s), ${page.phone.stats.wsOpened} WebSocket(s) in 27 s`);
  await page.close();
}
{
  const page = await openPage({});
  await sleep(2000);
  const second = await startChrome();
  await second.inject("window.__probe = { drawn: [] };");
  await second.open(`http://127.0.0.1:${PORTS.page}/#code=TESMAPS1&host=127.0.0.1&port=${PORTS.udp}`);
  await sleep(12_000);
  const before = await drawn(page.chrome);
  await sleep(1000);
  const after = await drawn(page.chrome);
  report("replaced", connections(page) === 2 && after === before, `${connections(page)} connections in 14 s, the first page drew ${after - before} frames in the last second`);
  await second.close();
  await page.close();
}
{
  const page = await openPage({});
  await sleep(2000);
  page.relay.udpBlocked = true;
  await sleep(15_000);
  const before = await drawn(page.chrome);
  await sleep(1000);
  const after = await drawn(page.chrome);
  report("blocked", page.phone.stats.wsOpened === 1 && after > before + 40, `${page.phone.stats.wsOpened} WebSocket(s), ${after - before} frames in the last second`);
  await page.close();
}
{
  const page = await openPage({ transport: "ws" });
  await sleep(2000);
  await page.relay.cut(6000);
  await sleep(4000);
  const before = await drawn(page.chrome);
  await sleep(1000);
  const after = await drawn(page.chrome);
  report("tcp", after > before + 40 && connections(page) === 0, `${page.phone.stats.wsOpened} WebSocket(s), ${after - before} frames in the second after 4 s`);
  await page.close();
}
process.exit(failed ? 1 : 0);
