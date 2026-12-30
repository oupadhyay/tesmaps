// The page server of the phone, for tests: the built page, transport.json, code.json and the WebSocket with video.
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import http from "node:http";
import { join, extname } from "node:path";

const TYPES = { ".html": "text/html", ".js": "text/javascript", ".css": "text/css", ".svg": "image/svg+xml", ".woff2": "font/woff2" };

export function readClip(path) {
  const bytes = readFileSync(path);
  const frames = [];
  for (let at = 0; at + 5 <= bytes.length;) {
    const size = bytes.readUInt32BE(at + 1);
    frames.push({ key: bytes[at] === 1, data: bytes.subarray(at + 5, at + 5 + size) });
    at += 5 + size;
  }
  return frames;
}

/** One frame with the 16-byte header of docs/protocol-phase0.md. */
export function videoPayload(frame, seq, timestampUs, width, height) {
  const out = Buffer.alloc(16 + frame.data.length);
  out[0] = 1;
  out[1] = frame.key ? 1 : 0;
  out.writeUInt16LE(seq & 0xffff, 2);
  out.writeBigUInt64LE(BigInt(Math.round(timestampUs)), 4);
  out.writeUInt16LE(width, 12);
  out.writeUInt16LE(height, 14);
  frame.data.copy(out, 16);
  return out;
}

function wsFrame(payload, op = 2) {
  const n = payload.length;
  const head = n < 126 ? Buffer.from([0x80 | op, n]) : n < 65536 ? Buffer.alloc(4) : Buffer.alloc(10);
  if (n >= 126) {
    head[0] = 0x80 | op;
    head[1] = n < 65536 ? 126 : 127;
    if (n < 65536) head.writeUInt16BE(n, 2);
    else head.writeBigUInt64BE(BigInt(n), 2);
  }
  return Buffer.concat([head, payload]);
}

/** Returns { stats, close }. [clip] plays on /ws at 60 fps and starts again at its keyframe for each request. */
export function startPhone({ port, dist, clip, width = 1280, height = 720, transport = "wt" }) {
  const frames = clip ? readClip(clip) : [];
  const stats = { wsOpened: 0, transportAsked: 0, messages: [] };
  let current = null;
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, "http://x");
    if (url.pathname === "/transport.json") {
      stats.transportAsked++;
      res.setHeader("content-type", "application/json");
      return res.end(JSON.stringify({ transport }));
    }
    if (url.pathname === "/code.json") return res.end('{"ok":true}');
    if (url.pathname === "/blank") return res.setHeader("content-type", "text/html").end("<!doctype html><title>test</title>");
    try {
      const file = url.pathname === "/" ? "index.html" : url.pathname.slice(1);
      const body = readFileSync(join(dist, file));
      res.setHeader("content-type", TYPES[extname(file)] ?? "application/octet-stream");
      res.end(body);
    } catch {
      res.statusCode = 404;
      res.end();
    }
  });
  server.on("upgrade", (req, socket) => {
    const accept = createHash("sha1").update(`${req.headers["sec-websocket-key"]}258EAFA5-E914-47DA-95CA-C5AB0DC85B11`).digest("base64");
    socket.write(`HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`);
    socket.setNoDelay(true);
    current?.destroy();
    current = socket;
    stats.wsOpened++;
    let at = 0;
    let seq = 0;
    const timer = setInterval(() => {
      if (frames.length === 0 || socket.writableLength > 200_000) return;
      const payload = videoPayload(frames[at % frames.length], seq++, performance.now() * 1000, width, height);
      at++;
      socket.write(wsFrame(payload));
    }, 1000 / 60);
    let rest = Buffer.alloc(0);
    socket.on("data", (data) => {
      rest = Buffer.concat([rest, data]);
      while (rest.length >= 6) {
        let n = rest[1] & 127;
        let head = 2;
        if (n === 126) { n = rest.readUInt16BE(2); head = 4; }
        if (rest.length < head + 4 + n) return;
        const mask = rest.subarray(head, head + 4);
        const payload = Buffer.from(rest.subarray(head + 4, head + 4 + n)).map((b, i) => b ^ mask[i % 4]);
        rest = rest.subarray(head + 4 + n);
        if (payload[0] !== 0x7b) continue;
        const msg = JSON.parse(payload.toString());
        stats.messages.push(msg);
        if (msg.type === "ping") socket.write(wsFrame(Buffer.from(JSON.stringify({ type: "pong", seq: msg.seq, clientTsMs: msg.clientTsMs, videoSeq: (seq - 1) & 0xffff }))));
        if (msg.type === "idr_request") at = 0;
      }
    });
    socket.on("error", () => {});
    socket.on("close", () => clearInterval(timer));
  });
  server.listen(port, "127.0.0.1");
  return { stats, close: () => { current?.destroy(); server.closeAllConnections(); server.close(); } };
}
