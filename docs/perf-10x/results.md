# Results: 0.5.0 against 0.4.1

State of 2026-12-30, code at `3ba029e`, base `5210d32` (0.4.1 plus the shared test tools).

**No tenfold gain across the board.** Four narrow parts got about 10x better or more. What a driver would notice got
1x to 4x better on a bad link in the test rig, about 6x fewer frames are lost through outages, and nothing changes on a
good link. Heat has not been shown to improve. 0.5.0 has never run on the phone or in the car.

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

- Everything on the phone with the app itself: heat, memory, hotspot radio, a phone in a pocket.
- `quickAck`, on by default: up to 25 ms less delay per large frame in a kernel test on the Pixel, but about twice the
  CPU per frame on that socket. A test over adb found no such delay in Android Auto. If the phone run shows no gain, turn it off.
- Android Auto's focus change with flow control on: 20 keyframe requests with a moving map (see `phone-runbook.md`).
- The car: Tesla's browser, its Wi-Fi, a real drive.

## Tests

99 web, 32 Rust, 150 Kotlin (2 skipped), none failed. The separate verifier found two faults, both fixed in `73f1896`,
and no way to a permanent stop, a crash or lost pairing data.
