# Phone runbook

What to run when the Pixel is on the cable, in this order. One command per step, all safe to repeat. Results go to
`.perf/` (ignored by git), and each step prints a table. Run everything from the root of the worktree.

**Rules.** Never uninstall `com.tesmaps.app` or clear its data. Never force-stop tesmaps or Android Auto while it streams,
and never open port 5277 to look at it: Android Auto's head unit server takes one connection and goes deaf after one that
ended without a goodbye. To free it, stop and start the server in Android Auto.

## What was already seen (2026-12-30, 02:14, ten minutes with the phone)

| Question | Answer |
|---|---|
| Can power be read by rail without root? | Yes. The stock `user` build gives 24 rails to `adb shell perfetto`, as energy counters, 4 times a second |
| Installed | 0.4.0-fit (code 2), debug build, so `run-as` works. Signed with the PC's key (`4b4a3c7e...`) |
| Android Auto | 18.3.665024 |
| Idle, screen in screensaver, charging | 1.2 W over all rails, 0.3 W of it Wi-Fi, in one window of 7.5 s |

## Steps

| # | Command | Time | Needs a person |
|---|---|---|---|
| 1 | `python3 tools/perf/phone.py` | 5 s | Accept USB debugging once |
| 2 | `adb -d pull "$(adb -d shell pm path com.tesmaps.app \| tr -d '\r' \| sed 's/package://')" .perf/apk/installed.apk` | 5 s | No. This is the way back after an update |
| 3 | `bash tools/perf/phone-logs.sh` | 10 s | No. Also shows drives since the last copy |
| 4 | `python3 tools/perf/ab.py run idle idle` | 5 min | tesmaps stopped |
| 5 | `python3 tools/perf/aa-window.py hold` | 1 min | **Android Auto > ⋮ > Start head unit server**; tesmaps stopped |
| 6 | `python3 tools/perf/aa-window.py late` | 2 min | Same |
| 7 | `python3 tools/perf/aa-window.py pace --power` | 6 min | Same. Leave the cable in |
| 8 | `python3 tools/perf/aa-window.py steady --seconds 30 --version 6.1` | 1 min | Same. Then once more with `hold --seconds 1 --version 6.1` |
| 9 | `python3 tools/perf/ab.py run wait` | 3 min | Tap **Start streaming** in tesmaps, source Android Auto |
| 10 | `python3 tools/perf/ab.py run move still still move` | 12 min | Same. Base of all comparisons |
| 11 | `bash tools/perf/native-bench.sh <old> <new> 5` | 6 min | No. Needs the arm64 benches of @native |
| 12 | Install the new build, see [install.md](install.md) | 1 min | Go-ahead of the coordinator. Stop streaming first |
| 13 | `python3 tools/perf/ab.py run move still still move` | 12 min | Tap **Start streaming**. Compare with step 10 |
| 14 | `python3 tools/perf/ab.py run flow-off flow-on flow-on flow-off` | 12 min | No |
| 15 | `python3 tools/perf/ab.py outage flow-off flow-on` | 4 min | No |
| 16 | `python3 tools/perf/ab.py run fps60 fps30 fps30 fps60` | 12 min | No |
| 17 | `python3 tools/perf/ab.py run hint-off hint-on hint-efficient hint-efficient hint-on hint-off` | 18 min | No |
| 18 | `adb -d shell am broadcast -n com.tesmaps.app/.DebugTuningReceiver --es flow on --es cap off --es hint on --ei fps 0` | 1 s | No. **Puts the switches back**: they outlive a restart. Check the defaults with @service |

With little time: 1, 2, 5, 10, 12, 13, 14, 15. Step 5 decides the design, 10 and 13 are before and after.

## Reading power

- `power.py` prints mW for each group of rails and CPU time for each process and thread, for example
  `python3 tools/perf/power.py show .perf/power/<file>.pftrace --from 10 --to 40`.
- **Use the rails, not the battery.** The battery's current is useless while the cable charges it. The rails are counted
  behind the charger, so charging does not change them. It does warm the phone, so both sides of a comparison need the
  cable. To keep the heat of charging out of it, start above 80% or limit charging in Android's settings.
- The sum of the rails is not the whole phone: speaker, some sensors and the losses of the converters are missing.
- Three small regulators hang behind bigger ones (`ddr.b`, `ufs`, `udfps`). That is read off their names, not off a
  circuit diagram. They count in their group but not in the sum.
- Nobody documents which rail feeds the video encoder. Compare `Multimedia` and `System fabric` between `still` and
  `move` to see which one moves.
- `Mcycles/s` compares work better than `CPU ms/s`: a slow core needs more ms for the same work.

## A fair comparison

- Order ABBA, so that slow warming hits both sides. `±` in the table is half the distance between two runs of the same
  state. A smaller change than that is noise.
- Each step waits until the skin is within 1 °C of the first step's start and the thermal status is 0, at most 8 minutes.
- 45 s to warm up, then 90 s of measuring. At 4 samples a second the ends of the window are off by at most 0.3%.
- On the cable the phone never sleeps deeply, so `idle` here is more than in a pocket. It is only there to subtract.
- Screen off, as on most of a drive (5 to 18% of the time on in three of the four drives).
- Old against new build cannot be ABBA without installing four times. Use steps 10 and 13 on the same evening, and
  repeat 10 with the old APK if the result is close.

## How the map moves without driving

`car.mjs` puts fingers on the page: 3 s drags to the left and back, each fourth round a pinch out and in, at the same
places and the same speed every time, and without a flick at the end. `aa-window.py` sends the same drags straight to
Android Auto. The map draws all the time, but it is not a drive: no GPS, no guidance, no turning map. So use these
numbers to compare, not to foretell a drive.

## The Mac as the car

- `car.mjs` starts its own Chrome, without a window and with a throwaway profile. `--headed` shows it.
- **Pairing code:** the script reads it from the app over USB (`run-as`), hands it to the page over the DevTools
  connection, and keeps it in memory only. It is in no file, no process list and no output. The page runs in a private
  window, so its own storage goes away too.
- **Way to the phone:** same Wi-Fi or the phone's hotspot. The app's page server listens only on 169.254.77.1. If the
  Mac does not reach it, the script prints the `sudo route` command to run. The hotspot is closer to the car, but it
  takes the Mac off its own Wi-Fi.
- Do not open the car's page elsewhere at the same time: the last page gets the stream.

## Flow control: what each result means

| Result of `aa-window.py hold` | Then |
|---|---|
| `SKIPS` | Flow control works as planned |
| `QUEUES` | Old pictures come after each outage. Flow control must stay off, or restart the stream after a long outage |
| `STOPS WAITING` | Android Auto sends on without ACKs. The queue behind the window must hold these frames. Seen on a Fairphone 4 with 300 ms and more |
| The session ends | The script says after how long. The safety ACK of `AapSession` must come well before that |

`pace` shows if ACKs at 30 per second give a steady 33 ms gap (`gap p50`, `gap p95`), and with `--power` what that saves.

Android Auto on the phone with the new code on this Mac, before anything is installed. The app must be stopped and the
head unit server started. Type `q` to end the runner, so that it says goodbye:

```bash
T=.perf/trees/<tree>     # python3 tools/perf/e2e.py build <worktree> makes it; the newest folder in .perf/trees
adb -d forward tcp:5277 tcp:5277
JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home JAVA_OPTS=-Djava.library.path=$T/out \
  $T/tools/desktop-runner/build/install/desktop-runner/bin/desktop-runner --android-auto 5277 --web $T/web/dist --port 18530 --udp 18521   # and with --no-flow
node tools/perf/car.mjs --url "http://localhost:18530/#code=TESMAPS1&host=127.0.0.1&port=18521" --move --seconds 60   # second terminal
```

## Known about Android Auto, from others

| Topic | What is known | Source |
|---|---|---|
| Late ACKs, measured | ACKs about 100 ms late: it slows down to about 10 fps and nothing piles up. 300 ms and more: it stops waiting and sends about 8 fps | [openhu #102](https://github.com/average-web-dev/openhu/pull/102), Fairphone 4 |
| Window, measured | 1 frame over Wi-Fi gives about 45 fps, 4 give about 50 | [android-auto-jetson #329](https://github.com/zucch1/android-auto-jetson/pull/329), Samsung A26 |
| No ACK at all | After 400 waits in a row it reports `VIDEO_ACK_TIMEOUT`. How long one wait is, is not known | [AARE notes](https://github.com/prototux/AARE/blob/main/docs/research/gearhead-notes.md), from the app's code |
| Heat | Limits the frame rate to 30 from thermal status 3 on, and to 15 at a higher level. This is a flag that Google can change | [open-android-auto](https://github.com/mrmees/open-android-auto/blob/main/docs/phenotype-flags.md), from the app's code |
| Keyframes | Every 60 s, but every 2 s if the car asks for protocol 6.0 or newer. Then it ignores ACKs, so it is one or the other | [ocbm](https://github.com/lvalen91/ocbm/blob/main/docs/androidauto/01_SESSION_AND_AV.md), seen with 6.1 |

Our own logs do not fully agree on heat: on 12-28 Android Auto sent a steady 28 fps at status 2, before status 3 was
ever reached. On 12-26 it sent 58 fps at status 2.
