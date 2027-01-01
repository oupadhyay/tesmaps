# Results of the 10x work

## On the phone (2026-12-30): 0.5.0 is not better

Pixel 9 Pro XL, real Android Auto, 1080p60, moving map, UDP over the phone's hotspot (2.4 GHz), a Mac's Chrome as the
car, 90 s per run. **0.5.0 drew fewer frames and froze more often than 0.4.0-fit on a good link.** No single change is
proven to be the cause. So from 0.5.1 on each one has a flag, all off by default (`phone-runbook.md`, "One change at a time").

| | 0.4.0-fit | 0.5.0 | |
|---|---|---|---|
| Runs | 2 | 6 | |
| Frames drawn per second | 58.4, 58.4 | 55.6, 51.0, 52.6, 57.9, 57.0, 56.7 | worse |
| Freezes over 200 ms per run | 0, 0 | 5, 7, 5, 1, 0, 1 | worse |
| Longest gap from Android Auto | 75, 81 ms | 326, 324, 279, 312, 140, 313 ms | worse |
| Gap from Android Auto, p95 | 41, 39 ms | 30, 32, 36, 30, 34, 34 ms | better |
| tesmaps' CPU per frame | 3.5, 3.8 ms | 3.2 to 3.3 ms | about 10% less |
| Power, sum of the rails | 3.1, 3.3 W | 3.0 to 3.8 W | no gain |

The comparison is not perfectly fair: 0.5.0 ran later, on a warmer phone (skin 36-40 instead of 33-34 C) and with a worse
link at first (round trip p95 129 instead of 58 ms, which may also be 0.5.0's own doing). To settle it, run
`ab.py run all-off all-on all-on all-off` with 0.5.1.

### Each switch by itself, on 0.5.0

| Switch | Runs | Result | Verdict |
|---|---|---|---|
| Quick ACKs | off 2, on 6 | Gap from Android Auto p95 43, 40 ms off (as 0.4.0-fit), 30-36 ms on. Freezes 0, 1 off and 0-7 on | Does what it should. Not proven to be visible |
| Flow control | off 3, on 2 of the same hour | Freezes 1, 1, 4 off and 0, 1 on. Longest gap from Android Auto 69-84 ms off, 140 and 313 ms on. 15% more CPU per frame | Not the cause of the freezes, as first suspected. No gain on a good link |
| Flow control, link gone 1 / 5 / 15 s | one run each | Fresh picture after 1.3 / 1.3 / 1.3 s off, 1.3 / 3.2 / 1.3 s on | No gain |
| 20 keyframe requests in 90 s | one run | It came back each time. 27 gaps over 200 ms, the longest 3.7 s, against 7 and 0.3 s without requests | No hang. Not compared with an older version |
| Network code, longer queue, touch, outage, heartbeat, CPU hint, 30 fps | none | No switch before 0.5.1, or no time | Open |

Where the heat is, with a moving map: Google Maps 815 ms of CPU per second, Android Auto 514, tesmaps 212, of 5221 for
the whole phone. **tesmaps is 4%, so no change in it can make the phone much cooler.** 1.1 W while waiting for a car, 3.2 W streaming.

### Found on the way

- 0.4.0-fit: if the phone and the page want different resolutions, the app opens a second connection to Android Auto
  55 ms after the first. Android Auto then answers nobody until its server is restarted by hand. 0.4.1 waits for the page.
- The app was set to TCP since the drive of 12-28 (18:21). Most of the network work counts only for UDP.
- Runs from 18:16 to 18:46 are not in here: the Mac's Chrome ran at low priority under `launchctl submit` and drew 11 to 23 fps.

# In the simulation: 0.5.0 against 0.4.1

State of 2026-12-30, code at `3ba029e`, base `5210d32` (0.4.1 plus the shared test tools).

**No tenfold gain across the board.** Four narrow parts got about 10x better or more. What a driver would notice got
1x to 4x better on a bad link in the test rig, about 6x fewer frames are lost through outages, and nothing changes on a
good link. Heat has not been shown to improve. The phone did not confirm these gains, see above.

## Whole path in Chrome

`tools/perf/e2e.py`: stand-in Android Auto, the real session and server, a simulated radio, real Chrome. Three drives of
60 s per link, median (range).

| | Link | 0.4.1 | 0.5.0 | |
|---|---|---|---|---|
| Age of what is on screen beyond what the radio forces, worst 1% | lossy | 371 ms (363-774) | 96 ms (85-565) | 3.9x, see note 1 |
| | hold | 88 ms (78-353) | 88 ms (82-553) | same |
| | clean | 35 ms | 32 ms | same |
| Age of a drawn picture, median | lossy | 54 ms | 38 ms | 1.4x |
| | clean | 27 ms | 31 ms | 4 ms worse, within the spread of page loads |
| Touch to new picture, p95 | lossy | 273 ms | 164 ms | 1.7x |
| | clean | 50 ms | 50 ms | same |
| Freezes over 200 ms per minute | lossy | 5.0 | 5.0 | same |
| | hold | 3.0 | 5.0 | not better, ranges overlap (1-5, 2-5) |
| Seconds frozen per minute | lossy | 2.3 | 1.3 | 1.8x |
| Video restarts, outages of 1, 5 and 15 s | outage | 7 | 1 | 7x |
| Frames lost, same outages | outage | 22.2% | 3.7% | 6x |
| Fresh picture after the 1 / 5 / 15 s outage | outage | 613 / 1543 / 1013 ms | 590 / 772 / 1005 ms | only the 5 s one, one run each |
| Server and page CPU | all | | | same within the spread |

1. The base swings a lot between rounds: an earlier round on the same Mac gave 135 ms for 0.4.1 and 102 ms for 0.5.0
   (with the page buffer that was dropped later). So the gain is somewhere between 1.3x and 4x.

## Parts

| | Where | 0.4.1 | 0.5.0 | |
|---|---|---|---|---|
| Recovery from 5% loss after a pause of 2.5 s | Rust test, simulated clock | 1829 ms | 52 ms | 35x |
| Page: parse one video frame | Mac | 24.8 µs, 23.6 KB | 2.5 µs, 2.6 KB | 10x, too small a share to show in page CPU |
| Page: touch event to network | Mac, Chrome | 16 ms | 1.2-1.7 ms | 10x, mostly hidden by the wait for the next frame |
| Stale picture, bench, lossy, three held-back drives | Mac | 141 / 340 / 164 ms | 50 / 31 / 38 ms | 3x / 11x / 4x, measured at `cb70e48` |
| Same, hold | Mac | 39 / 31 / 47 ms | 33 / 16 / 33 ms | 1.2x to 1.9x |
| Android Auto session, per frame | Mac | 33.9 µs, 119 KB | 16.3 µs, 17 KB | 2x, 7x less memory |
| Network server CPU, per frame | **Pixel** | 2309 µs | 1612 µs | 30% less |

## Heat

Not shown. On the Pixel, streaming at 60 fps costs 2.6 to 3.6 W without our app; the parts we control are small next to
Android Auto's drawing and encoding, the radio and the screen. Limiting Android Auto to 30 fps saved about 9% in one
noisy test and raised the median delay from 12 to 84 ms, so it ships off. The rule that would do this by temperature
only writes to the log.

## Tried and dropped

| What | Why |
|---|---|
| New page buffer (`5b68bb5`) | Pictures about 8 ms older. In Chrome no clear gain in freezes or lost frames. Replays of the logged drives did show 6-12% fewer pauses, so it can be tried again in the car |
| Limiting the frame rate by default | More delay for little power |
| Android Auto protocol 6.1 | Ignores the acknowledgements that flow control needs |

## Not proven

- The gains on a bad link, outside the simulation. The phone was only tested next to the Mac.
- The car: Tesla's browser, its Wi-Fi, a real drive.
- 0.5.1 on the phone.

## Tests

0.5.1: 102 web, 34 Rust, 153 Kotlin (2 skipped), none failed. The separate verifier found two faults, both fixed in `73f1896`,
and no way to a permanent stop, a crash or lost pairing data.
