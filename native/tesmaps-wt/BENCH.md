# Network bench: what was tried

Rig: `cargo build --release -p tesmaps-wt-bench`, then
`target/release/tesmaps-wt-bench run --radio clean|hold|lossy --seed 1 --seconds 60 [--flow]`.
Base is commit 5210d32. All numbers are from a Mac (M3) that other jobs used too, none from a phone.
`idealP99` cannot be reached: it ignores that the radio passes 40 Mbit/s. `boundP99` counts that. For seeds 1-3 a
simulation puts it 50.7 ms above ideal on hold and lossy without flow control, and 28.6 ms with it.

## Recovery after a radio pause

`staleP99 - idealP99` in ms, lossy radio, 60 s, seeds 1 / 2 / 3. **One run each, three to six at a time, on a loaded
machine.** The old congestion control swings between 97 and 749 on the same seed, so this table shows which variants
are worth a real comparison, and not how large the gain is. For that, alternate old and new (see "Open").

| Variant | Seed 1 | Seed 2 | Seed 3 | Verdict |
|---|---|---|---|---|
| Base (cubic, 10 MB below the queue) | 194 | 440 | 749 | another set, one run at a time: 168 / 329 / 149 |
| 512 KB below the queue, cubic, no probes | 176 | 331 | 97 | window ends at 40-56 KB, about three frames |
| the same with probes | 112 | 1145 | 179 | a closed window blocks the probes too |
| BBR (quinn's), no probes | 47 | 151 | 77 | good, but experimental in quinn |
| Own controller, no probes | 43 | 172 | 53 | fails when no new frame comes, see the test |
| **Own controller, probes from 8 ms** | 38 | 147 | 39 | taken |
| Probes from 4 ms | 48 | 147 | 46 | no gain, more packets |
| First probe at 50 ms, then from 16 ms | 56 | 169 | 43 | no gain |
| 256 KB below the queue | 54 | 191 | 38 | no gain |
| 1 MB below the queue | 64 | 158 | 43 | no gain |
| **Taken variant, `--flow`** | 48 | 40 | 44 | |
| Cubic, no probes, `--flow` | 53 | 142 | 139 | |
| Probes from 4 ms, first at 20 ms, `--flow` | 42 | 60 | 39 | no clear gain |

Hold radio: base 28 / 145 / 25, taken 27 / 141 / 29, taken with `--flow` 26 / 41 / 28.

Clean radio, 20 s, seed 1, alternating, 3 pairs: median staleP99 32.1 (30.3-32.2) before, 34.4 (30.1-34.5) after.
That is within the noise of a machine with load 10-14, but it is not proof that nothing got worse.
All 1200 frames arrived in each run, so 60 fps, also with `--flow` (0 frames withheld).

Tests in `crates/tesmaps-wt/tests/radio_pause.rs`: a 4 s outage with flow control refuses no frame and reports each one
once; after 2.5 s with no new frame the picture moves within 250 ms (without probes: not within 1 s); a lost first
answer costs 0.3 s instead of 1.0 s at connect.

From `send_video` to the report on a clean link: p50 10.6, p95 27.0, p99 30.2 ms (two runs of 20 s).

A link that is too slow (a copy of the rig with 4 Mbit/s and a queue of 100 packets, for 8 Mbit/s of video, one run):
9% of the packets are lost instead of 3%, 508 frames arrive instead of 464, median staleness 3.2 s instead of 3.9 s,
and 0.37 s with `--flow`. A window that grows four times faster lost 25%.

## CPU of the phone process

Instructions per frame, because `cpuUsPerFrame` follows the Mac's load and core type. Clean radio.

| Variant | kinstr per frame | Runs |
|---|---|---|
| Base | 687 | 3, alternating with the next |
| **Final: one thread, opt-level 3, fat LTO** | 631 | 3 |
| Two threads / one thread, else equal | 718 / 635 | 2 each |
| opt-level "s", thin / 3, fat (one thread) | 635 / 587 | 3 each |
| current_thread runtime instead of one worker | 637, no gain | 3 |
| Initial packet size 1452 | 693 against 690, no gain | 1 |
| ACK_FREQUENCY, one ACK for 10 packets | 600 against 690 | 1; not taken: we do not know that the car's Chrome supports it |
| Floor: 12 plain sends and 4 receives per frame, no QUIC | 449-465 | 2 |

So 8% fewer instructions, and no measurable change of `cpuUsPerFrame` (249 and 250 us). Tenfold is not possible on the
Mac: two thirds of the cost are the kernel's sends. AES is about 1% of the samples. Android can pass a frame to the
kernel in about two sends (GSO); whether it does on the hotspot is not checked.

## Open

- The gain on lossy from alternating runs, 3 per seed.
- The phone: CPU, GSO, the thread name, and the real Wi-Fi.
- The rig's car is a quinn client, which acknowledges every second packet. Chrome decides that by its own rules.
