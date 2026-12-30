# 10x plan: latency, smoothness and heat (on top of 0.4.1)

Branch `perf-10x-claude`, based on `f5442e1`.

## What the car logs say

Four drives on 2026-12-26 and 2026-12-28 (302 minutes with a car connected).

| Finding | Evidence | Consequence |
|---|---|---|
| Most freezes come from the link | 12-28 drive: in 739 of 856 seconds with a freeze, nothing arrived for more than 200 ms (median of the worst gap 325 ms) while Android Auto had no gap that long | Recover the moment the radio is back |
| The stalls do not depend on the load | RTT p95 and the share of stalls are as bad below 0.5 Mbit/s as above 9 Mbit/s | A lower bitrate does not fix them. It is not a full queue, but a radio that goes away |
| The page waits on purpose | Buffer delay p50 51-60 ms, p95 94-163 ms | Buffer less when the link is calm |
| One refused frame costs a restart of Android Auto's video, 0.9 s without a picture | 75 and 102 times on 12-26, 11 on 12-28 | Never refuse a frame: stop Android Auto from making it |
| At thermal level 3 Android Auto sends 29 fps, whatever the resolution | Both days. At level 2 it still sent 58 fps on 12-26 | Stay below level 3 |
| The backlog is invisible | quinn buffers up to 10 MB per connection below our 60-frame queue | Bound it, so that the phone knows what the car has |

## Architecture

```mermaid
flowchart LR
  AA[Android Auto encoder] -->|video, at most 10 unacked| AAP[core-aap session]
  AAP -->|frame| SVC[service]
  SVC -->|send_video| Q[Rust queue and QUIC]
  Q -->|Wi-Fi| PAGE[car page: decode, pace, draw]
  Q -.->|onVideoDelivered| SVC
  SVC -.->|onVideoDelivered, setMaxFps| AAP
  AAP -.->|MEDIA_ACK when the car has it| AA
  HEAT[thermal status and headroom] -.-> SVC
  PAGE -.->|touch, heartbeat| Q
  classDef phone fill:#dbeafe,stroke:#1d4ed8,color:#111
  classDef car fill:#dcfce7,stroke:#15803d,color:#111
  classDef os fill:#fef3c7,stroke:#b45309,color:#111
  class AAP,SVC,Q phone
  class PAGE car
  class AA,HEAT os
```

The main idea is the dotted path. Today every frame is acknowledged at once, so Android Auto never learns that the
link is down: it keeps rendering and encoding frames that arrive late or are thrown away. Acknowledging a frame only
when it has left the phone makes Android Auto itself pause and resume. The same lever limits the frame rate for heat
without a restart.

**Unproven until a phone is connected:** that Android Auto skips frames, rather than queueing them, while its window is
full. So flow control must be a switch, with the old behaviour as the fallback.

## Measures

| # | Measure | How | Base | Goal |
|---|---|---|---|---|
| M1 | Stale picture beyond what the radio forces (`staleP99 - idealP99`) | `tesmaps-wt-bench`, 60 s, hold and lossy | see results | 10x less |
| M2 | CPU and bytes allocated per frame in the tesmaps process | JVM bench, `cpuUsPerFrame` | see results | 10x less where the work is ours |
| M3 | Video restarts caused by the send queue | bench with a long outage, tests | 11 to 102 per drive | 0 |
| M4 | Delay that the page adds on purpose | `replay.ts` schedules, Chrome | p50 51-60 ms | 10x less on a calm link, no more pauses than today |
| M5 | Time from "the link is back" to a moving picture | Chrome and relay | 5 s or more after an outage | 10x less |
| M6 | Power by rail, temperature, fps over time | Pixel, Perfetto rails | needs the phone | measured, not promised |

A tenfold cut of the phone's total heat is not possible from this app alone: Android Auto's own drawing and encoding,
the hotspot radio, GPS and the car's cabin stay. M6 says how much of the total is ours.
