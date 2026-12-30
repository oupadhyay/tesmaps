// Makes the H.264 test clips in web/.cache/clips (ignored by git): node perf/make-clips.mjs
// A picture with map-like detail moves under a fixed box, as a map does under Android Auto's cards. H.264 baseline,
// 60 fps, one reference frame, no B-frames, one keyframe at the start: what Android Auto sends.
import { execFileSync } from "node:child_process";
import { mkdirSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const DIR = fileURLToPath(new URL("../.cache/clips/", import.meta.url));
const SECONDS = 20;

/** Splits Annex-B into frames. x264 writes one slice per frame here, so each slice NAL ends a frame. */
export function splitFrames(annexB) {
  const starts = [];
  for (let i = 0; i + 3 < annexB.length; i++) {
    if (annexB[i] === 0 && annexB[i + 1] === 0 && annexB[i + 2] === 1) starts.push(annexB[i - 1] === 0 ? i - 1 : i);
  }
  const frames = [];
  let from = 0;
  starts.forEach((start, i) => {
    const type = annexB[annexB.indexOf(1, start) + 1] & 0x1f;
    const end = starts[i + 1] ?? annexB.length;
    if (type !== 1 && type !== 5) return;
    frames.push({ key: type === 5, data: annexB.subarray(from, end) });
    from = end;
  });
  return frames;
}

/** The format of `tesmaps-wt-demo --clip`: [keyframe u8][length u32 BE][Annex-B] for each frame. */
export function clipFile(frames) {
  return Buffer.concat(frames.map(({ key, data }) => {
    const head = Buffer.alloc(5);
    head[0] = key ? 1 : 0;
    head.writeUInt32BE(data.length, 1);
    return Buffer.concat([head, data]);
  }));
}

function make(name, width, height, mbit, keyEvery) {
  const map = `mandelbrot=size=${width * 2}x${height * 2}:start_scale=0.02:end_scale=0.02:rate=60`;
  const filter =
    `[0:v]trim=end_frame=1,loop=-1:1,setpts=N/60/TB,crop=${width}:${height}:x='(iw-ow)/2*(1+sin(t/3))':y='(ih-oh)/2*(1+cos(t/4))'[m];` +
    `[m]drawbox=x=30:y=30:w=${Math.round(width / 3)}:h=${Math.round(height / 5)}:color=0x1a73e8:t=fill,format=yuv420p`;
  const raw = execFileSync("ffmpeg", [
    "-loglevel", "error", "-f", "lavfi", "-i", map, "-filter_complex", filter, "-t", String(SECONDS), "-r", "60",
    "-c:v", "libx264", "-profile:v", "baseline", "-preset", "veryfast", "-tune", "zerolatency", "-threads", "3",
    "-x264-params", `keyint=${keyEvery}:min-keyint=${keyEvery}:scenecut=0:ref=1:slices=1:sliced-threads=0:aud=0`,
    "-b:v", `${mbit}M`, "-maxrate", `${mbit}M`, "-bufsize", `${mbit / 4}M`, "-f", "h264", "-"
  ], { maxBuffer: 1 << 28 });
  const frames = splitFrames(raw);
  writeFileSync(`${DIR}${name}.clip`, clipFile(frames));
  const keys = frames.filter((f) => f.key).length;
  console.log(`${name}: ${frames.length} frames, ${keys} keyframes, ${(raw.length * 8 / SECONDS / 1e6).toFixed(1)} Mbit/s`);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  mkdirSync(DIR, { recursive: true });
  make("720p", 1280, 720, 6, 100000);
  make("1080p", 1920, 1080, 11, 100000);
  // For the recovery test: the demo server cannot make a keyframe on demand after its queue overflowed.
  make("720p-keys", 1280, 720, 6, 30);
}
