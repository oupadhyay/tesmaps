# tesmaps Phase 0 Smoke Test Checklist (Juniper + Pixel)

Purpose: Validate every high-risk transport, decode, audio, mic, touch, and Drive-mode gate on real hardware before building the full Android Auto (AAP) bridge in Phase 1.

Hardware under test:
- Car: 2026 Tesla Model Y Premium (Juniper, MCU3 AMD Ryzen, Chromium 148)
- Phone: Stock Pixel 9 Pro XL or Pixel 11 Pro Fold (Android 15/16/17, non-rooted)
- Web Client: Served by the phone at `https://<name>.duckdns.org:8443/` (certificate from `tools/setup-web-cert.ps1`). The GitHub Pages copy (`https://oupadhyay.github.io/tesmaps/`) works only if the browser grants local-network permission.

---

## Pre-Drive Preparation (Home Wi-Fi / Park)

1. **Install & Launch Android Smoke App**:
   - Run `pnpm build` in `web/` first, then install the debug APK built from `android/` with `libtesmaps_wt.so` (`arm64-v8a`). The APK bundles `web/dist`.
   - Run `tools/setup-web-cert.ps1` once, and again before the certificate expires.
   - Grant runtime permissions: `BLUETOOTH_CONNECT`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`.
   - Confirm Pixel Bluetooth is paired to the Tesla for media + phone calls (HFP).
   - Enable Pixel Wi-Fi Hotspot (5 GHz preferred) and connect Tesla Wi-Fi to the Pixel hotspot with **"Remain connected in Drive"** checked.
2. **Prime Offline Service Worker Cache (One-Time Online Load)**:
   - Start streaming in the app (step 3). With the Tesla on the Pixel hotspot and mobile data on (needed for DNS), open `https://<name>.duckdns.org:8443/` in the Tesla browser.
   - Wait 3 seconds for `sw.js` to precache `index.html`, JS/CSS bundles, and `audio-worklet.js`.
   - Turn off mobile data on the Pixel and reload the page to confirm **offline launch succeeds**.
3. **Pair Once**:
   - In the Android app, leave **Details > Phone address** at `169.254.77.1` (Android drops hotspot packets sent to `9.9.0.1` and `198.18.0.1`), tap **Start streaming**, accept the Android VPN prompt, and note the 8-character pairing code.
   - If Android silently auto-cancels the VPN prompt (`DISALLOW_CONFIG_VPN` policy or another VPN app set as Always-on, even while disconnected), the screen turns orange: either tap **Open VPN settings** to disable Always-on VPN, or tap **Start without VPN** to bind directly to the detected Pixel hotspot IPv4 address (`ap0`/`ap_br_*`/`wlan1`) without `VpnService`.
   - On the blue sign in the Tesla browser, enter the 8-character code and displayed host IP (`169.254.77.1:4433` in VPN mode, or the detected `<hotspot-ip>:4433` in Direct mode) and tap **Connect**. The host is under **Advanced**.

---

## Phone Screen and Battery (from 0.2.0-road-sign)

- Blue: ready or waiting. Black: connected, or no touch for 30 s. Orange: connection lost, VPN blocked, or an error.
- The video source, the Android Auto session and the low-latency Wi-Fi lock start when the car connects. They stop 60 s after it leaves. The first picture therefore takes longer than in earlier builds.
- The app stops by itself after 10 minutes without a car. Start it again on the phone.
- Telemetry has one sample every 5 s, and memory is measured once a minute.

## Picture Shape (from 0.4.0-fit)

The page tells the phone how much room it has, on connect and 0.7 s after a resize (`viewport` in the `config` message). The phone then restarts Android Auto (about 2 s) with margins that give this shape, and the page cuts the margins off. A change under 2% is ignored. The log records each shape as `picture_shape`.

Check in the car: split view and full screen both fill the page, taps land on their buttons near all four edges, and search still shows the keyboard.

## Car Page and Log (from 0.3.0-smooth)

- Signs: blue asks for the code or is connecting, orange means that the phone does not answer or refused the code.
- Over the picture, a small **Controls** tab hangs from the top edge for 5 s. Touch the top edge of the screen to get it back. Numbers, tests and the report are under **Controls > Details**.
- The phone keeps one `tesmaps-session-<UTC time>.jsonl` for each of the last 20 sessions. The last line, `session_summary`, has the frames not drawn, freezes, round trip times and median fps. Nothing is uploaded.
- The log has no pairing code, addresses, network or device names, touch positions or spoken words. Files of older versions are cleaned at the first start.
- A freeze is more than 200 ms without a new picture while Android Auto's picture moved.
- Android has no public API for the hotspot band, so `hotspotBand` is `unavailable`. With the phone on USB, `adb shell dumpsys wifi` shows it.

---

## Installing a PC Build from the Mac

Builds are kept on the PC in `C:\dev\tesmaps-builds`, named by label and commit. On the PC, `tools/send-apk.ps1 -Label <name>` keeps the current debug APK and sends it to the Mac's Downloads folder over Tailscale (`-WithScript` also sends `install-apk.sh`). On the Mac, with the phone on USB:

```bash
bash ~/Downloads/install-apk.sh --check                 # which build is on the phone
bash ~/Downloads/install-apk.sh tesmaps-<name>.apk      # install, or go back to an older one
```

The first connection needs USB debugging on and **Allow USB debugging** accepted on the phone. Do not install an APK built on the Mac over a PC build: the signing key differs. Do not uninstall the app: that deletes the pairing code and both certificates.

---

## Car Visit Order (one visit)

At home, do the preparation above once with a laptop on the Pixel hotspot in place of the car.

1. **Park, page**: open `https://<name>.duckdns.org:8443/` in the Tesla browser. If it does not load, note the browser error. `DNS_PROBE` or "not found" means the name did not resolve; a timeout means the Tesla cannot reach `169.254.77.1`.
2. **Park, WebTransport**: in the app, set **Details > Connection** to UDP. Pair. **Show numbers** must say `UDP`. If it says `TCP`, the page left UDP by itself: the phone log has the reason in `leftUdp`. Do rows 1a, 2a-2c, 3a, 3b, 4a, 4b.
3. **Park, wss**: set **Details > Connection** to TCP while the stream runs. The page reconnects by itself and the numbers show `TCP`. Repeat 1a, 2a, 2c.
4. **Park, Android Auto**: in Android Auto settings, open **⋮ > Start head unit server** (again after each phone reboot). In the app, set **Details > Show** to Android Auto. Check the map, touch, and that guidance and music play over Bluetooth. This needs `tools/fetch-aa-identity.ps1 -Install` once.
   - **Voice**: tap the microphone in Android Auto and ask for a place. The app uses the phone's own microphone. Repeat with the phone locked. The log has a `voice_start` and a `voice_stop` line for each request. `voice_stop` says who ended it: normally "Android Auto closed it". After 120 s the app stops the recording itself ("time limit of 120 s"). In the same line, a peak near -96 dBFS or "silenced by Android" means that Android did not let the app record. In that case, stop and start streaming with the app on screen.
5. **Drive**: a passenger operates the browser. Do rows 1b and 2a on WebTransport first. If the stream stops, wait 10 s: the page moves to TCP by itself after about 7 s. If it does not, switch to `wss` in the app.
6. **Export**: download the browser report and export the JSONL before you stop streaming.

If neither transport connects but the page loads, export the logs and stop: the page server and `wss` share one port, so this result points to the pairing code or the app, not the network.

---

## Phase 0 Pass / Fail Test Matrix

Turn on **Controls > Details > Show numbers** before running tests. Tap **Mark this moment** before each test step so timestamps align between browser and Pixel JSONL logs.

| # | Test | Procedure | Pass Criteria | Fallback / Action on Fail |
| :--- | :--- | :--- | :--- | :--- |
| **1a** | **WebTransport in Park (LNA + Cert Hash)** | From the phone-hosted page, connect to `https://169.254.77.1:4433/wt` in Park. | Picture visible, RTT `< 20 ms`, zero LNA permission prompt, cert hash accepted cleanly. | If the page does not load, check DNS and the certificate. If the page loads but the stream does not, read the orange sign. |
| **1b** | **WebTransport in Drive (UDP 4433)** | Shift into Drive and drive a short loop (5 min) while watching the numbers. | Connection stays alive in Drive, UDP `:4433` not blocked, RTT stable, reconnects cleanly after Wi-Fi toggle. | If Juniper blocks UDP `:4433` or cross-origin WebTransport in Drive, the page moves to TCP `:8443` by itself. To force it, set **Details > Connection** to TCP in the app. |
| **2a** | **H.264 1080p60 WebCodecs + WebGL2** | Observe moving bar + frame counter at `1080p60` in Park and Drive. | `renderFps` ~58-60 fps, `renderer: webgl2`, `decodeQueueSize <= 2`, zero stutter or growing memory over 10 min. | Choose **Controls > 720p** to verify resolution switching and thermal/CPU headroom. |
| **2b** | **IDR Keyframe Recovery** | Tap **Refresh picture** in Details (and toggle Wi-Fi briefly). | Stream recovers within `< 500 ms` with no stuck/corrupted macroblocks. | Verify Android `SyntheticH264Encoder` prepends SPS/PPS on every IDR. |
| **2c** | **Multi-Touch Accuracy** | Turn on **Show touches** in Details; tap corners, drag, and pinch with 2 fingers. | Touch dots align with finger tips; zero browser scroll/zoom interference. | Check `getVideoDisplayRect()` aspect fit if letterboxed. |
| **3a** | **Browser WebAudio (`AudioWorklet`)** | Tap **Browser sound** in Details (tap **Turn on sound** if prompted). Test in Park and Drive. | Clean 3-second test chime plays through Tesla speakers with `underruns: 0`; note whether audio continues or is muted by Tesla OS when shifting into Drive. | If Tesla OS mutes browser audio in Drive, rely on Test 3b (BT HFP SCO) + BT A2DP for navigation/media. |
| **3b** | **BT HFP SCO Navigation Clip** | Tap **Bluetooth call sound** in Details while Tesla plays native Spotify/FM audio. Measure `scoSetupMs`. | Tesla smoothly ducks native audio, plays the full chime without clipping the first syllable (adjust HFP padding `0..800 ms` if clipped), and cleanly restores native audio within 2 s (no phantom call UI). | Tune leading silence padding (`400 ms` default) on Pixel app and re-test. |
| **4a** | **Mic Probe (BT HFP SCO Cabin Mic)** | Tap **Car microphone** in Details and speak a test phrase; lock Pixel screen and repeat. | Live `rmsDb` responds to voice (>-45 dBFS speaking vs <-60 dBFS quiet); no Android 15/16 `SecurityException` on `microphone` FGS. | Record exact `SecurityException` / OS behavior in smoke report; test 4b fallback. |
| **4b** | **Mic Probe (Pixel Built-In Mic)** | Tap **Phone microphone** in Details and speak; repeat with Pixel screen off. | Live `rmsDb` responds clearly with screen on and off; confirm startup latency `< 300 ms`. | Document whether screen-off mic capture requires active FGS before screen lock. |
| **5** | **Screen-Off Endurance (15-30 min)** | Lock Pixel screen (`Power` button), keep stream active at `1080p60` for 15-30 min. | Steady 60 fps, zero Doze drops, stable Pixel PSS/Heap MB, acceptable battery drain and thermal behavior. | Verify `PARTIAL_WAKE_LOCK`, `WifiLock`, and battery optimization exemption on Pixel. |

---

## Capturing & Archiving Results

1. In the Tesla browser, tap **Controls > Details > Save report** (or copy telemetry snapshots via the Pixel app).
2. In the Pixel Android app, tap **Export Telemetry JSONL** to save the merged phone + browser telemetry file.
3. Record pass/fail outcomes and measured numbers (`RTT`, `renderFps`, `droppedFrames`, `scoSetupMs`, `HFP padding`, `mic rmsDb`, `PSS MB`) before starting Phase 1 AAP integration.
