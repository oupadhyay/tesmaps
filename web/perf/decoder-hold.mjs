// How many frames does the browser's decoder keep back? node perf/decoder-hold.mjs
// Feeds 720p.clip at 60 fps and compares the SPS as it is (its VUI says max_num_reorder_frames = 0) with the same
// SPS without a VUI. Chrome's H264Decoder then has to assume reordering and keeps a full picture buffer.
import { fileURLToPath } from "node:url";
import { startChrome, FRAME_CLOCK, sleep } from "./chrome.mjs";
import { readClip, startPhone } from "./phone.mjs";

class Bits {
  constructor(bytes) { this.bits = [...bytes].flatMap((b) => [7, 6, 5, 4, 3, 2, 1, 0].map((i) => (b >> i) & 1)); this.at = 0; }
  u(n) { let v = 0; while (n--) v = v * 2 + this.bits[this.at++]; return v; }
  ue() { let zeros = 0; while (this.u(1) === 0) zeros++; return 2 ** zeros - 1 + this.u(zeros); }
}

/** Removes the VUI from a baseline SPS NAL (without start code). */
export function withoutVui(nal) {
  const rbsp = Buffer.from(nal.filter((b, i) => !(b === 3 && nal[i - 1] === 0 && nal[i - 2] === 0)));
  const r = new Bits(rbsp.subarray(4));
  r.ue(); r.ue(); // seq_parameter_set_id, log2_max_frame_num_minus4
  const pocType = r.ue();
  if (pocType === 0) r.ue();
  else if (pocType === 1) throw new Error("picture order count type 1 is not supported here");
  const refs = r.ue(); r.u(1); r.ue(); r.ue(); // max_num_ref_frames, gaps, width, height
  if (r.u(1) === 0) r.u(1);
  r.u(1);
  if (r.u(1)) { r.ue(); r.ue(); r.ue(); r.ue(); }
  const kept = r.bits.slice(0, r.at).concat(0, 1); // vui_parameters_present_flag = 0, then the stop bit
  while (kept.length % 8) kept.push(0);
  const body = [];
  for (let i = 0; i < kept.length; i += 8) body.push(parseInt(kept.slice(i, i + 8).join(""), 2));
  const out = [...rbsp.subarray(0, 4)];
  for (const b of body) { if (b <= 3 && out.at(-1) === 0 && out.at(-2) === 0) out.push(3); out.push(b); }
  return { nal: Buffer.from(out), pocType, refs };
}

const clip = readClip(fileURLToPath(new URL("../.cache/clips/720p.clip", import.meta.url))).slice(0, 180);
const key = clip[0].data;
const spsAt = key.indexOf(Buffer.from([0, 0, 1, 0x67])) + 3;
const spsEnd = key.indexOf(Buffer.from([0, 0, 1]), spsAt);
const stripped = withoutVui(key.subarray(spsAt, key[spsEnd - 1] === 0 ? spsEnd - 1 : spsEnd));
console.log(`SPS ${key.subarray(spsAt + 1, spsAt + 4).toString("hex")}, picture order type ${stripped.pocType}, ${stripped.refs} reference frame(s)`);
const noVui = [{ key: true, data: Buffer.concat([key.subarray(0, spsAt), stripped.nal, key.subarray(spsEnd - 1)]) }, ...clip.slice(1)];

const phone = startPhone({ port: 18302, dist: fileURLToPath(new URL("../dist", import.meta.url)) });
const chrome = await startChrome();
await chrome.open("http://127.0.0.1:18302/blank");
await sleep(500);
console.log("frame clock", JSON.stringify(await chrome.run(FRAME_CLOCK)));
for (const [name, frames] of [["with VUI", clip], ["without VUI", noVui]]) {
  for (const hardware of ["prefer-hardware", "prefer-software"]) {
    const data = JSON.stringify(frames.map((f) => f.data.toString("base64")));
    const result = await chrome.run(`(async () => {
      const frames = ${data}.map((s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0)));
      const sent = [], took = [], held = []; let out = 0, error = null;
      const decoder = new VideoDecoder({ output(f) { took.push(performance.now() - sent[f.timestamp]); out++; f.close(); }, error(e) { error = String(e); } });
      decoder.configure({ codec: "avc1.420020", hardwareAcceleration: "${hardware}", optimizeForLatency: true });
      const start = performance.now();
      for (let i = 0; i < frames.length && !error; i++) {
        while (performance.now() < start + i * 1000 / 60) await new Promise((r) => setTimeout(r, 1));
        if (i > 30) held.push(i - out);
        sent[i] = performance.now();
        decoder.decode(new EncodedVideoChunk({ type: i ? "delta" : "key", timestamp: i, data: frames[i] }));
      }
      took.sort((a, b) => a - b); held.sort((a, b) => a - b);
      if (decoder.state !== "closed") decoder.close();
      return { decodeMsP50: took[took.length >> 1], decodeMsP95: took[Math.floor(took.length * .95)], heldFramesP50: held[held.length >> 1], error };
    })()`);
    console.log(name.padEnd(12), hardware.padEnd(16), JSON.stringify(result));
  }
}
await chrome.close();
phone.close();
