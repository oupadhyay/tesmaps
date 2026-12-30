// A UDP and TCP relay that can be cut, as the car's Wi-Fi is. Import it, or run it:
//   node perf/relay.mjs udp:18310:18311 tcp:18320:18321 [control:18330]
//   curl 'http://127.0.0.1:18330/cut?ms=6000'    nothing passes in either direction for 6 s
// While it is cut, UDP packets are lost. TCP bytes come after the cut at the time of TCP's own next attempt: 0.3, 0.9,
// 2.1 s ... after the first lost byte, and 1, 3, 7 s ... after the start of a new connection.
import dgram from "node:dgram";
import http from "node:http";
import net from "node:net";
import { fileURLToPath } from "node:url";

export class Relay {
  #closers = [];
  #tcp = new Set();
  #cutUntil = 0;
  udpBlocked = false;
  onUplink = null;
  #held = null;

  get isCut() {
    return performance.now() < this.#cutUntil;
  }

  cut(ms) {
    this.#cutUntil = performance.now() + ms;
    return new Promise((done) => setTimeout(done, ms));
  }

  /** Forwards the bytes of [from] to [to] in order. */
  #forward(from, to, isNew) {
    let waiting = null;
    const wait = (firstTryMs) => {
      waiting = [];
      let tryMs = firstTryMs;
      const again = () => setTimeout(() => {
        tryMs *= 2;
        if (this.isCut) return again();
        for (const data of waiting) to.write(data);
        waiting = null;
      }, tryMs);
      again();
    };
    if (isNew && this.isCut) wait(1000);
    from.on("data", (data) => {
      if (!waiting && this.isCut) wait(300);
      if (waiting) waiting.push(data);
      else to.write(data);
    });
  }

  /** Keeps the packets toward the page for [ms] and then lets them go together, as short pauses in the car do. */
  hold(ms) {
    if (this.#held) return;
    this.#held = [];
    setTimeout(() => {
      const held = this.#held;
      this.#held = null;
      for (const pass of held) pass();
    }, ms);
  }

  udp(from, to) {
    const front = dgram.createSocket({ type: "udp4", recvBufferSize: 4 << 20, sendBufferSize: 4 << 20 });
    const backs = new Map();
    front.on("message", (packet, client) => {
      if (this.isCut || this.udpBlocked) return;
      this.onUplink?.(packet.length);
      let back = backs.get(client.port);
      if (!back) {
        back = dgram.createSocket({ type: "udp4", recvBufferSize: 4 << 20, sendBufferSize: 4 << 20 });
        back.on("message", (answer) => {
          if (this.isCut || this.udpBlocked) return;
          const pass = () => front.send(answer, client.port, client.address);
          if (this.#held) this.#held.push(pass);
          else pass();
        });
        backs.set(client.port, back);
      }
      back.send(packet, to, "127.0.0.1");
    });
    front.bind(from, "127.0.0.1");
    this.#closers.push(() => { front.close(); for (const b of backs.values()) b.close(); });
    return this;
  }

  tcp(from, to) {
    const server = net.createServer((client) => {
      const phone = net.connect(to, "127.0.0.1");
      for (const [a, b] of [[client, phone], [phone, client]]) {
        a.setNoDelay(true);
        this.#tcp.add(a);
        this.#forward(a, b, a === client);
        a.on("error", () => {});
        a.on("close", () => { this.#tcp.delete(a); b.destroy(); });
      }
    });
    server.listen(from, "127.0.0.1");
    this.#closers.push(() => { server.close(); for (const s of this.#tcp) s.destroy(); });
    return this;
  }

  close() {
    for (const close of this.#closers) close();
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const relay = new Relay();
  for (const arg of process.argv.slice(2)) {
    const [kind, from, to] = arg.split(":");
    if (kind === "udp") relay.udp(Number(from), Number(to));
    if (kind === "tcp") relay.tcp(Number(from), Number(to));
    if (kind === "control") {
      http.createServer((req, res) => {
        const ms = Number(new URL(req.url, "http://x").searchParams.get("ms"));
        if (ms > 0) void relay.cut(ms);
        res.end(ms > 0 ? "cut\n" : "use /cut?ms=6000\n");
      }).listen(Number(from), "127.0.0.1");
    }
  }
}
