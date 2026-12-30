#!/usr/bin/env python3
"""
The Wi-Fi between phone and car: a UDP relay with the radio model of tesmaps-wt-bench (same seed, same pauses).

  relay.py --listen 18520 --to 18521 --radio clean|hold|lossy --seed 1 --seconds 60 [--outage 20:5 40:15]
           [--tcp-listen 18530 --tcp-to 18531]     the page and its TCP fallback pass the same radio

TCP waits for the radio in every mode: its own resending hides the loss. That is kind to TCP, since real resending waits
longer and longer in a long outage.

--outage <at>:<seconds>  the radio is gone for so long, on top of the model; packets of that time are lost.
The clock starts when a line arrives on stdin, so that the start-up of the browser is not part of the run. Prints one
JSON line at the end of --seconds: when the radio was away (this machine's clock), and packets and bytes.
"""
import argparse
import asyncio
import collections
import json
import math
import socket
import sys
import time

MASK = (1 << 64) - 1


class Random:
    """SplitMix64, as in the bench."""

    def __init__(self, seed):
        self.state = seed

    def next(self):
        self.state = (self.state + 0x9E3779B97F4A7C15) & MASK
        z = self.state
        z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9 & MASK
        z = (z ^ (z >> 27)) * 0x94D049BB133111EB & MASK
        return ((z ^ (z >> 31)) >> 11) / (1 << 53)

    def between(self, low, high):
        return low + (high - low) * self.next()

    def exponential(self, mean):
        return -mean * math.log(1 - self.next())


def pauses(kind, seed, seconds):
    """When the radio is away, as [from, to) in ms. Must stay the same as pauses() in tesmaps-wt-bench."""
    random, result = Random(seed), []
    at = 1500.0
    while kind != "clean" and at < seconds * 1000:
        if random.next() < 0.13:
            length = min(120 + random.exponential(160), 1000)
        else:
            length = random.between(25, 90)
        result.append((at, at + length))
        at += length + 60 + random.exponential(800)
    return result


class Direction:
    """A queue in front of a radio with a fixed rate, 2 ms of delay and pauses."""
    QUEUE, BYTES_PER_MS, DELAY_MS = 600, 5000.0, 2.0

    def __init__(self, relay, send):
        self.relay, self.send = relay, send
        self.queue = collections.deque()
        self.free_at = 0.0
        self.timer = None
        self.lost = self.packets = self.bytes = 0

    def push(self, packet):
        self.packets += 1
        self.bytes += len(packet)
        now = self.relay.now()
        away = self.relay.away(now)
        if len(self.queue) >= self.QUEUE or (away and (away[2] or self.relay.lossy)):
            self.lost += 1
            return
        self.queue.append((now, packet))
        if self.timer is None:
            self.pump()

    def pump(self):
        self.timer = None
        while self.queue:
            now = self.relay.now()
            away = self.relay.away(now)
            ready = max(away[1] if away else 0, self.queue[0][0] + self.DELAY_MS, self.free_at)
            if ready > now:
                self.timer = self.relay.loop.call_later((ready - now) / 1000, self.pump)
                return
            packet = self.queue.popleft()[1]
            self.free_at = max(self.free_at, now - 1) + len(packet) / self.BYTES_PER_MS
            self.send(packet)


class Relay:
    def __init__(self, args):
        self.loop = asyncio.get_running_loop()
        self.lossy = args.radio == "lossy"
        outages = [(float(a) * 1000, (float(a) + float(b)) * 1000, True) for a, b in (o.split(":") for o in args.outage)]
        self.plan = sorted([(a, b, False) for a, b in pauses(args.radio, args.seed, args.seconds)] + outages)
        self.started = None  # Until then the link is clean.
        self.next = 0
        self.car = None

    def now(self):
        return time.monotonic() * 1000

    def begin(self):
        self.started = self.now()
        self.plan = [(a + self.started, b + self.started, lost) for a, b, lost in self.plan]

    def away(self, now):
        """The pause or outage at this moment as (from, to, is lost), or None."""
        if self.started is None:
            return None
        while self.next < len(self.plan) and self.plan[self.next][1] <= now:
            self.next += 1
        # An outage may cover several pauses, so take the end that is furthest away.
        here = [p for p in self.plan[self.next:self.next + 40] if p[0] <= now < p[1]]
        return max(here, key=lambda p: p[1]) if here else None


class Socket(asyncio.DatagramProtocol):
    def __init__(self, received):
        self.received = received

    def datagram_received(self, data, address):
        self.received(data, address)

    def error_received(self, error):
        pass  # An earlier packet found nobody. The next one may.


def address(text):
    """'18521' on this Mac, or '<host>:<port>' elsewhere, such as the phone."""
    host, _, port = text.rpartition(":")
    return host or "127.0.0.1", int(port)


def udp(port, host="127.0.0.1"):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    for option in (socket.SO_RCVBUF, socket.SO_SNDBUF):
        sock.setsockopt(socket.SOL_SOCKET, option, 1 << 21)
    sock.bind((host, port))
    return sock


async def tcp_side(relay, reader, writer):
    try:
        while data := await reader.read(65536):
            await asyncio.sleep(Direction.DELAY_MS / 1000)
            while away := relay.away(relay.now()):
                await asyncio.sleep((away[1] - relay.now()) / 1000)
            writer.write(data)
            await writer.drain()
    except OSError:
        pass
    finally:
        writer.close()


async def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--listen", type=int, required=True)
    parser.add_argument("--to", type=address, required=True)
    parser.add_argument("--tcp-listen", type=int)
    parser.add_argument("--tcp-to", type=address)
    parser.add_argument("--radio", choices=["clean", "hold", "lossy"], default="hold")
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--seconds", type=float, default=60)
    parser.add_argument("--outage", nargs="*", default=[])
    args = parser.parse_args()
    relay = Relay(args)
    server = args.to

    def from_car(data, address):
        relay.car = address
        up.push(data)

    front, _ = await relay.loop.create_datagram_endpoint(lambda: Socket(from_car), sock=udp(args.listen))
    back, _ = await relay.loop.create_datagram_endpoint(lambda: Socket(lambda data, _: down.push(data)), sock=udp(0, "0.0.0.0"))
    up = Direction(relay, lambda p: back.sendto(p, server))
    down = Direction(relay, lambda p: relay.car and front.sendto(p, relay.car))
    if args.tcp_listen:
        async def connected(reader, writer):
            try:
                far_reader, far_writer = await asyncio.open_connection(*args.tcp_to)
            except OSError:
                return writer.close()
            await asyncio.gather(tcp_side(relay, reader, far_writer), tcp_side(relay, far_reader, writer))

        await asyncio.start_server(connected, "127.0.0.1", args.tcp_listen)
    print("ready", flush=True)
    await relay.loop.run_in_executor(None, sys.stdin.readline)
    before = (down.packets, down.bytes, up.packets)
    relay.begin()
    wall = time.time() * 1000 - relay.started
    await asyncio.sleep(args.seconds)
    print(json.dumps({"startMs": wall + relay.started, "seconds": args.seconds,
                      "away": [[wall + a, wall + b] for a, b, _ in relay.plan if a < relay.started + args.seconds * 1000],
                      "downPackets": down.packets - before[0], "downBytes": down.bytes - before[1],
                      "upPackets": up.packets - before[2], "lost": down.lost + up.lost}), flush=True)
    await relay.loop.run_in_executor(None, sys.stdin.readline)  # Goes on relaying until the rig is done.


if __name__ == "__main__":
    asyncio.run(main())
