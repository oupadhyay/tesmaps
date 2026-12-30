// CPU of the ways to put a decoded picture on the screen. node perf/draw.mjs [720p|1080p] [seconds] [rounds]
// The GPU process does most of this work, so its CPU time counts too. One decoder and one draw for each refresh.
import { fileURLToPath } from "node:url";
import { startChrome, FRAME_CLOCK, sleep, quantile } from "./chrome.mjs";
import { startPhone } from "./phone.mjs";

const [clip = "720p", seconds = "8", rounds = "3"] = process.argv.slice(2);
const phone = startPhone({ port: 18302, dist: fileURLToPath(new URL("../.cache/clips", import.meta.url)) });
const results = {};
const METHODS = ["none", "texImage2D", "texStorage+texSubImage2D", "canvas2d", "bitmaprenderer"];
for (let round = 0; round < Number(rounds); round++) {
  for (const method of METHODS) {
    const chrome = await startChrome({ width: 1280, height: 720 });
    await chrome.open("http://127.0.0.1:18302/blank");
    await sleep(500);
    const clock = await chrome.run(FRAME_CLOCK);
    await chrome.run(`(async () => {
      document.body.style.margin = 0;
      const canvas = document.body.appendChild(document.createElement("canvas"));
      canvas.width = 1280; canvas.height = 720;
      const bytes = new Uint8Array(await (await fetch("/${clip}.clip")).arrayBuffer());
      const view = new DataView(bytes.buffer);
      const frames = [];
      for (let at = 0; at < bytes.length;) { const n = view.getUint32(at + 1); frames.push([bytes[at], bytes.subarray(at + 5, at + 5 + n)]); at += 5 + n; }
      const method = "${method}";
      const queue = []; let i = 0; window.drawn = 0;
      const decoder = new VideoDecoder({ output: (f) => queue.push(f), error: (e) => { window.failed = String(e); } });
      decoder.configure({ codec: "avc1.42E028", hardwareAcceleration: "prefer-hardware", optimizeForLatency: true });
      let draw;
      if (method.startsWith("tex")) {
        const gl = canvas.getContext("webgl2", { alpha: false, antialias: false, depth: false, stencil: false });
        const program = gl.createProgram();
        for (const [type, source] of [[gl.VERTEX_SHADER, "#version 300 es\\nout vec2 uv;void main(){vec2 p=vec2(gl_VertexID&1,gl_VertexID>>1);uv=vec2(p.x,1.-p.y);gl_Position=vec4(p*2.-1.,0,1);}"], [gl.FRAGMENT_SHADER, "#version 300 es\\nprecision mediump float;uniform sampler2D t;in vec2 uv;out vec4 c;void main(){c=texture(t,uv);}"]]) {
          const shader = gl.createShader(type); gl.shaderSource(shader, source); gl.compileShader(shader); gl.attachShader(program, shader);
        }
        gl.linkProgram(program); gl.useProgram(program);
        gl.bindTexture(gl.TEXTURE_2D, gl.createTexture());
        for (const p of [gl.TEXTURE_WRAP_S, gl.TEXTURE_WRAP_T]) gl.texParameteri(gl.TEXTURE_2D, p, gl.CLAMP_TO_EDGE);
        for (const p of [gl.TEXTURE_MIN_FILTER, gl.TEXTURE_MAG_FILTER]) gl.texParameteri(gl.TEXTURE_2D, p, gl.LINEAR);
        let ready = false;
        draw = (f) => {
          if (method === "texImage2D") gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, f);
          else {
            if (!ready) gl.texStorage2D(gl.TEXTURE_2D, 1, gl.RGBA8, f.displayWidth, f.displayHeight);
            ready = true;
            gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, gl.RGBA, gl.UNSIGNED_BYTE, f);
          }
          gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
        };
      } else if (method === "canvas2d") {
        const ctx = canvas.getContext("2d", { alpha: false });
        draw = (f) => ctx.drawImage(f, 0, 0, 1280, 720);
      } else if (method === "bitmaprenderer") {
        const ctx = canvas.getContext("bitmaprenderer", { alpha: false });
        draw = (f) => createImageBitmap(f).then((b) => ctx.transferFromImageBitmap(b));
      } else draw = () => {};
      requestAnimationFrame(function tick() {
        const [key, data] = frames[i % frames.length];
        decoder.decode(new EncodedVideoChunk({ type: key ? "key" : "delta", timestamp: i++, data }));
        const f = queue.shift();
        if (f) { const done = draw(f); window.drawn++; if (done) done.then(() => f.close()); else f.close(); }
        requestAnimationFrame(tick);
      });
    })()`);
    await sleep(2000);
    const before = { ...(await chrome.cpu()), drawn: await chrome.run("window.drawn") };
    await sleep(Number(seconds) * 1000);
    const after = { ...(await chrome.cpu()), drawn: await chrome.run("window.failed ?? window.drawn") };
    const n = after.drawn - before.drawn;
    (results[method] ??= []).push({ hz: clock.hz, frames: n, renderer: (after.renderer - before.renderer) * 1e6 / n, gpu: (after.GPU - before.GPU) * 1e6 / n });
    await chrome.close();
  }
}
for (const [method, runs] of Object.entries(results)) {
  const m = (key) => quantile(runs.map((r) => r[key]), .5);
  console.log(`${clip} ${method.padEnd(25)} ${m("frames")} frames at ${m("hz")} Hz, CPU per frame: page ${m("renderer")} us, GPU process ${m("gpu")} us`);
}
phone.close();
