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
| s without a new picture | - | 146 | 154 | 74.2 | 122 |
| while Android Auto was sending | - | 120 | 106 | 47.0 | 101 |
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
| battery % per hour (minutes on battery) | - | - | 18.3 (20) | 9.4 (71) | 4.4 (14) |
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
- **Battery**: only the stretches on battery count. Android calls a slow charger 'not charging', so a stretch in which
  the level rose is left out. The best number is the 70 minutes of 12-28 without a charger.

## The rig, base commit 5210d32

`python3 tools/perf/e2e.py compare 5210d32 --radio clean hold lossy`, seeds 1-3, 60 s each: the median and the range of
the three runs. This Mac had a load of 8 to 10 from other work. What the rows mean: [rig.md](rig.md).

| | clean | hold | lossy |
|---|---|---|---|
| pictures drawn per second | 59.9 (59.4-59.9) | 56.9 (56.6-57.3) | 56.0 (55.8-56.5) |
| age of a drawn picture, p50 ms | 30.4 (24.1-34.1) | 37.1 (36.2-54.3) | 63.4 (43.3-76.5) |
| … p95 | 37.2 (33.9-38.5) | 89.1 (75.2-92.2) | 142.6 (105.5-144.7) |
| … p99 | 39.5 (34.4-43.0) | 210.0 (154.5-604.9) | 294.1 (284.7-627.8) |
| age of what is on screen, p50 ms | 38.6 (32.8-42.7) | 47.8 (44.4-60.9) | 74.0 (57.6-84.6) |
| … p95 | 47.4 (44.5-51.7) | 123.0 (92.1-168.9) | 200.1 (142.3-253.9) |
| … p99 | 54.3 (49.8-55.8) | 247.2 (193.8-770.8) | 408.7 (349.5-806.2) |
| … p99 if only the radio cost time | 19.0 (18.8-19.1) | 171.7 (118.9-415.9) | 171.7 (118.9-415.8) |
| … p99 beyond the radio (M1) | 35.4 (30.8-36.7) | 75.5 (74.9-354.8) | 289.7 (177.8-390.4) |
| freezes over 200 ms, per minute | 0.0 (0.0-0.0) | 3.0 (1.0-5.0) | 4.0 (4.0-8.1) |
| … pauses of the radio over 200 ms | 0.0 (0.0-0.0) | 3.0 (3.0-5.0) | 3.0 (3.0-5.0) |
| seconds frozen | 0.00 (0.00-0.00) | 1.23 (0.29-1.62) | 2.03 (1.34-2.15) |
| made but not drawn, % | 0.17 (0.11-1.01) | 5.21 (4.51-5.60) | 6.72 (5.74-6.83) |
| not made, window full | 0 (0-0) | 0 (0-0) | 0 (0-0) |
| video restarts | 0.0 (0.0-0.0) | 0.0 (0.0-0.0) | 0.0 (0.0-0.0) |
| fresh picture after a pause, ms | - | 164 (139-203) | 204 (176-410) |
| touch to Android Auto, p50 ms | 2.9 (2.7-3.0) | 2.7 (2.6-2.8) | 3.0 (2.8-3.1) |
| … p95 | 3.7 (3.4-3.9) | 47.9 (32.9-50.1) | 58.4 (6.1-101.6) |
| touch to new picture, p50 ms | 49.4 (32.6-49.4) | 50.8 (48.8-66.2) | 82.9 (65.9-83.3) |
| … p95 | 50.5 (34.3-51.1) | 149.5 (136.4-229.9) | 245.6 (146.7-294.5) |
| server CPU, ms per s | 37 (35-40) | 31 (31-32) | 34 (29-38) |
| page CPU, ms per s | 179 (168-184) | 152 (150-160) | 167 (136-175) |
| sent, MB | 60.6 (60.5-60.6) | 60.5 (60.5-60.5) | 62.1 (61.9-62.3) |
| packets from the car | 7518 (7459-7593) | 7842 (7809-7861) | 8700 (8586-8778) |

Link gone completely, one run (`e2e.py outage 5210d32`). *Fresh* is the first picture made after the link came back:

| Link gone | Fresh picture after |
|---|---|
| 1 s | 713 ms |
| 5 s | 1641 ms |
| 15 s | 983 ms (the page had moved to TCP) |

Android Auto's video restarted 7 times in that run, and 23% of its pictures were never drawn. A first run gave 1345, 1554
and 977 ms, but the runner had a fault then: it did not follow the page to TCP.
