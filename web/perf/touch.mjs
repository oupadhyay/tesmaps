// From the finger to the network, inside the page: time from the browser's event to the write of the touch message.
// node perf/touch.mjs [base|new|both]     A finger moves for 5 s, with one touch event about every 9 ms.
import { openPage } from "./page.mjs";
import { quantile, sleep } from "./chrome.mjs";

const HOOK = `(() => {
  const times = window.__touch = [];
  let eventAt = null, seenAt = null;
  for (const type of ["pointerdown", "pointerrawupdate", "pointermove", "pointerup"]) {
    // The oldest event that is not sent yet counts, as in the page's own touchSendMs.
    addEventListener(type, (e) => { eventAt ??= e.timeStamp; seenAt ??= performance.now(); }, { capture: true });
  }
  const write = WritableStreamDefaultWriter.prototype.write;
  WritableStreamDefaultWriter.prototype.write = function (bytes) {
    if (bytes[0] === 0x10 && eventAt !== null) { times.push([performance.now() - eventAt, bytes[6], performance.now() - seenAt]); eventAt = seenAt = null; }
    return write.call(this, bytes);
  };
})();`;

for (const version of { base: ["base"], new: ["new"] }[process.argv[2]] ?? ["base", "new"]) {
  const page = await openPage({ version, inject: HOOK });
  await sleep(2000);
  const touch = (type, x) => page.chrome.send("Input.dispatchTouchEvent", { type, touchPoints: type === "touchEnd" ? [] : [{ x, y: 300, id: 1 }] });
  await touch("touchStart", 100);
  const start = performance.now();
  for (let i = 1; performance.now() - start < 5000; i++) {
    void touch("touchMove", 100 + (i % 1000));
    await sleep(8);
  }
  await touch("touchEnd");
  await sleep(300);
  const moves = (await page.chrome.run("__touch")).filter((t) => t[1] === 2);
  const ms = moves.map((t) => t[0]);
  console.log(`${version}: ${moves.length} moves in 5 s, event to write p50 ${quantile(ms, .5)} ms, p95 ${quantile(ms, .95)} ms, max ${quantile(ms, 1)} ms; of that inside the page p50 ${quantile(moves.map((t) => t[2]), .5)} ms, p95 ${quantile(moves.map((t) => t[2]), .95)} ms`);
  await page.close();
}
process.exit(0);
