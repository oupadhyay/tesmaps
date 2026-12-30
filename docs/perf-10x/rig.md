# The rig without a phone

```bash
python3 tools/perf/e2e.py compare 5210d32 <worktree or commit>          # hold and lossy radio, seeds 1-3, 60 s each: about 14 min
python3 tools/perf/e2e.py outage  5210d32 <worktree or commit>          # link gone for 1 s, 5 s and 15 s: about 4 min
python3 tools/perf/e2e.py run <x> --radio lossy --seed 1 --window deaf  # one run, and one of Android Auto's bad cases
python3 tools/perf/test_perf.py                                         # the calculations, 1 s
```

`5210d32` is the base. The command builds both sides by itself. The first build takes about a minute and the clip another
one. It needs Google Chrome, Node 22 or newer, the Android SDK, JDK 21 and `web/node_modules` in this worktree.

```mermaid
flowchart LR
  FAKE[fake-aa.py: protocol, window, clip of a moving map] --> AAP[AapSession]
  AAP --> RUN[desktop-runner]
  RUN --> RUST[Rust server through JNI]
  RUST --> RADIO[relay.py: the radio of tesmaps-wt-bench]
  RADIO --> PAGE[the real page in Chrome]
  PAGE -.->|touches| RADIO
  HOOK[car.mjs: which picture is drawn, and when] --- PAGE
  classDef real fill:#dcfce7,stroke:#15803d,color:#111
  classDef model fill:#fef3c7,stroke:#b45309,color:#111
  class AAP,RUST,PAGE real
  class FAKE,RUN,RADIO,HOOK model
```

Green is the code that ships. The rest stands in for the phone, the air and the car.

| Row | Meaning |
|---|---|
| age of a drawn picture | From the moment Android Auto made it until it is given to the canvas. The screen's own delay comes on top |
| age of what is on screen | The same, asked at every millisecond, so waiting for the next picture counts |
| p99 beyond the radio (M1) | What is left after taking off the pauses that no software can avoid. This one also has decoding and pacing in it, which `tesmaps-wt-bench` has not |
| freezes over 200 ms | The map moves all the time here, so every such gap is one. It does not use the page's own counter |
| made but not drawn | Pictures that Android Auto made and nobody saw |
| touch to new picture | From the finger on the page to the first picture that Android Auto made after it got the touch |

**How far to trust it**

- The radio's pauses are the same as the bench's for the same seed, checked against its printed bounds for seeds 1-3.
- Chrome draws 60 times a second and the source sends 60 pictures a second, but not in step. That alone moves the
  median age by up to 16 ms between runs. Compare medians over several seeds, never single runs.
- The processor numbers are this Mac's. They show a direction only. The phone's come from `ab.py` and `native-bench.sh`.
- The stand-in obeys the window as Android Auto is believed to. `aa-window.py hold` on the phone tells which of
  `--window skip`, `queue` and `deaf` is right.
- **The wait for TCP acknowledgements inside the phone is not in here, so quick ACKs (`quickack`) show no gain.** On Android,
  frames above 16 KB leave Android Auto up to 45 ms late. macOS does not do this: 474 frames above 17 KB came through
  within 0.2 ms of the small ones (p99), also with Nagle on and one write for each TLS record, which is what triggers it on
  Android. The three 57 ms gaps a second of the drives are therefore missing on both sides of each comparison. Only the
  phone can show that part (`ab.py run quickack-off quickack-on ...`), and an Android kernel (`ackdelay`).
- The TCP fallback passes the same pauses, but waits only as long as the radio is away. Real TCP waits longer.
