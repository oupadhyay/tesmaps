# Baseline

## The drives so far

Made by `python3 tools/perf/drive-report.py --md` from the logs on this Mac. The next drive goes next to them with one
command: `bash tools/perf/phone-logs.sh`, or `python3 tools/perf/drive-report.py --base <folder>`.

|  | 2026-12-23 05:06Z | 2026-12-27 01:56Z | 2026-12-27 05:02Z | 2026-12-29 00:10Z | 2026-12-29 02:18Z |
|---|---|---|---|---|---|
| app version | ? | 0.3.0-smooth | 0.3.0-smooth | 0.3.1-smooth | 0.3.1-smooth |
| minutes with a car | 30.4 | 81.5 | 75.8 | 109 | 13.4 |
| resolution (lines) | 1080 | 720/1080 | 720 | 720/1080 | 720 |
| freezes per minute | - | 3.3 | 1.6 | 8.2 | 5.6 |
| s without a new picture | 0 | 146 | 154 | 74.2 | 122 |
| while Android Auto was sending | 0 | 120 | 106 | 47.0 | 101 |
| s disconnected, then back | 94.8 | 76.4 | 30.0 | 107 | 0.8 |
| not drawn % | 12.6 | 4.7 | 3.0 | 1.6 | 11.8 |
| RTT ms p50 | 9.7 | 15.6 | 11.5 | 14.9 | 21.9 |
| RTT ms p95 | 45.6 | 112 | 54.3 | 123 | 111 |
| RTT ms p99 | 85.8 | 231 | 103 | 242 | 270 |
| buffer delay ms p50 | - | 51 | 57 | 60 | 66 |
| buffer delay ms p95 | - | 111 | 94 | 163 | 147 |
| worst arrival gap in a second, ms p50 | - | 83.9 | 84.3 | 106 | 113 |
| worst arrival gap in a second, ms p95 | - | 408 | 174 | 410 | 1005 |
| touch send ms p95, median | - | 1.6 | 12.6 | 12.1 | 12.9 |
| frames refused, queue full | 0 | 75 | 102 | 10 | 6 |
| frames refused until a keyframe | 0 | 256 | 228 | 17 | 7 |
| keyframes asked by the page | 45 | 129 | 109 | 62 | 141 |
| Mbit/s median, picture moving | 4.8 | 6.7 | 6.2 | 1.6 | 3.2 |
| app memory MB (PSS) | 95.5 | 95.3 | 87.2 | 75.9 | 148 |
| battery % per hour, not charging | - | -4.1 | -4.4 | 5.3 | 4.4 |
| heat 0 (none): minutes | - | 9.4 | 4.6 | 2.9 | 0.0 |
| heat 0 fps, moving, p50 / p90 | - | 58 / 59 | 58 / 59 | 59 / 59 | - |
| heat 1 (light): minutes | - | 46.2 | 71.2 | 14.7 | 3.2 |
| heat 1 fps, moving, p50 / p90 | - | 58 / 60 | 56 / 59 | 44 / 51 | 27 / 54 |
| heat 2 (moderate): minutes | - | 24.5 | 0.0 | 8.1 | 8.4 |
| heat 2 fps, moving, p50 / p90 | - | 58 / 59 | - | 26 / 30 | 40 / 43 |
| heat 3 (severe): minutes | - | 1.4 | 0.0 | 83.4 | 1.8 |
| heat 3 fps, moving, p50 / p90 | - | 29 / 29 | - | 29 / 29 | 28 / 29 |
| heat 4 (critical): minutes | - | 0.0 | 0.0 | 0.0 | 0.0 |
| heat 4 fps, moving, p50 / p90 | - | - | - | - | - |

How to read it:

- Times are UTC. The evening of 12-26 in the car is 12-27 in UTC, and so on. The first column is an old version whose
  log has no freezes, heat or buffer delay.
- **Freezes** are counted by the page: more than 200 ms without a new picture while Android Auto's own timestamps went
  on. With flow control Android Auto stops during an outage, so its timestamps stand still too, and this counter then
  misses freezes. Until that is fixed, compare **s without a new picture** and the arrival gaps instead.
- **s without a new picture** contains the times when the map stood still. The line below it holds only the seconds
  in which Android Auto was sending.
- **Heat**: the frame rate counts samples of 5 s with at least 15 fps, so that a still map does not lower it. At level 3
  it is 29 fps on every drive. At level 2 the drives differ: 58 fps on 12-26, but 26 and 40 fps on 12-28.
- **Battery**: minus means that the level rose while Android reported no charging. A charger that is too slow is called
  'not charging'. Only the two drives of 12-28 say something: 4 to 5% per hour, with part of the way on a charger.
