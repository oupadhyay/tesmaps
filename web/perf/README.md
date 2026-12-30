# Measurements of the page

Real Chrome, headless, with its own profile. Numbers count only if the frame clock runs at 60 Hz; each script checks
or prints it. Results swing with the load of the machine, so compare `base` and `new` in turns.

## Setup, once

```sh
cd web
node perf/make-clips.mjs                                          # H.264 clips in .cache/clips
mkdir -p .cache/base && git archive 5210d32 . | tar -x -C .cache/base   # the version to compare with
ln -s "$PWD/node_modules" .cache/base/node_modules && (cd .cache/base && npm run -s build)
npm run -s build
(cd ../native/tesmaps-wt && CARGO_TARGET_DIR="$PWD/../../web/.cache/target" cargo build --release -p tesmaps-wt-demo)
```

`DEMO=<path>` selects another demo server, for example one of another branch. `DIST=<path>` selects another built page.

## Scripts

| Command | Question |
|---|---|
| `node perf/pacing.mjs dev\|held-out\|curve\|quickack [folder with tesmaps-logs-*]` | Delay against pauses, hitches and frames not drawn |
| `node perf/stream.mjs both calm\|bursts 720p 20 4` | The same in Chrome, and CPU for each frame. `THROTTLE=4` slows the page's CPU |
| `node perf/recovery.mjs both 2000,6000,15000 3 [udp-blocked]` | Time from the end of an outage to a moving picture |
| `node perf/rules.mjs` | Still picture, replaced page, change to TCP, outage over TCP |
| `node perf/touch.mjs` | Time from a touch event to the network |
| `node --expose-gc perf/cpu.mjs` | Time and bytes of the page's own code for each frame |
| `node perf/draw.mjs 720p 8 3` | CPU of the ways to draw a frame |
| `node perf/decoder-hold.mjs` | Frames that the decoder keeps back, with and without a VUI in the SPS |
| `node perf/relay.mjs udp:18310:18311 control:18330` | A UDP and TCP relay that can be cut, for other tests |

The relay loses UDP packets while it is cut, and delivers TCP bytes at the time of TCP's next attempt. The logs stay
outside the repository.
