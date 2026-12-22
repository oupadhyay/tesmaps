# tesmaps Phase 0 Smoke Test Checklist (Juniper + Pixel)

Purpose: Validate every high-risk transport, decode, audio, mic, touch, and Drive-mode gate on real hardware before building the full Android Auto (AAP) bridge in Phase 1.

Hardware under test:
- Car: 2026 Tesla Model Y Premium (Juniper, MCU3 AMD Ryzen, Chromium 148)
- Phone: Stock Pixel 9 Pro XL or Pixel 11 Pro Fold (Android 15/16/17, non-rooted)
- Web Client: Static build deployed to `https://oupadhyay.github.io/tesmaps/` via `.github/workflows/pages.yml` (or local HTTPS dev host)

---

## Pre-Drive Preparation (Home Wi-Fi / Park)

1. **Install & Launch Android Smoke App**:
   - Install debug APK built from `android/` with `libtesmaps_wt.so` (`arm64-v8a`).
   - Grant runtime permissions: `BLUETOOTH_CONNECT`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`.
   - Confirm Pixel Bluetooth is paired to the Tesla for media + phone calls (HFP).
   - Enable Pixel Wi-Fi Hotspot (5 GHz preferred) and connect Tesla Wi-Fi to the Pixel hotspot with **"Remain connected in Drive"** checked.
2. **Prime Offline Service Worker Cache (One-Time Online Load)**:
   - While Tesla has connectivity (home Wi-Fi or Tesla cellular), open `https://oupadhyay.github.io/tesmaps/` in the Tesla browser.
   - Wait 3 seconds for `sw.js` to precache `index.html`, JS/CSS bundles, and `audio-worklet.js`.
   - Switch Tesla Wi-Fi strictly to the Pixel hotspot (no external internet needed afterward) and reload `https://oupadhyay.github.io/tesmaps/` to confirm **offline launch succeeds**.
3. **Pair Once**:
   - In the Android app, leave Virtual IP at `9.9.0.1`, tap **Start Smoke Server**, accept the Android VPN prompt, and note the 8-character **Pairing Code** and cert SHA-256 prefix.
   - If Android silently auto-cancels the VPN prompt (`DISALLOW_CONFIG_VPN` policy or another VPN app set as Always-on, even while disconnected), check the inline diagnostic message: either tap **Open VPN Settings** to disable Always-on VPN, or tap **Use Hotspot (No VPN)** to bind directly to the detected Pixel hotspot IPv4 address (`ap0`/`ap_br_*`/`wlan1`) without `VpnService`.
   - In the Tesla browser pairing modal, enter the 8-character code and displayed host IP (`9.9.0.1:4433` in VPN mode, or the detected `<hotspot-ip>:4433` in Direct mode), confirm the SHA-256 prefix matches the Pixel screen, and tap **Save & Connect**.

---

## Phase 0 Pass / Fail Test Matrix

Enable **Telemetry** in the top-right HUD before running tests. Tap **Mark** before each test step so timestamps align between browser and Pixel JSONL logs.

| # | Test | Procedure | Pass Criteria | Fallback / Action on Fail |
| :--- | :--- | :--- | :--- | :--- |
| **1a** | **WebTransport in Park (LNA + Cert Hash)** | Connect to `https://9.9.0.1:4433/wt` in Park. | Green status dot, RTT `< 20 ms`, zero LNA permission prompt, cert hash accepted cleanly. | Try `198.18.0.1` or `169.254.77.1` preset to isolate LNA vs VPN routing; inspect browser error string in standby card. |
| **1b** | **WebTransport in Drive (UDP 4433)** | Shift into Drive and drive a short loop (5 min) while watching Telemetry overlay. | Connection stays alive in Drive, UDP `:4433` not blocked, RTT stable, reconnects cleanly after Wi-Fi toggle. | If Juniper blocks UDP `:4433` or cross-origin WebTransport in Drive, pivot to Option B/C (`wss://` TCP `:8443`). |
| **2a** | **H.264 1080p60 WebCodecs + WebGL2** | Observe moving bar + frame counter at `1080p60` in Park and Drive. | `renderFps` ~58-60 fps, `renderer: webgl2`, `decodeQueueSize <= 2`, zero stutter or growing memory over 10 min. | Toggle `720p60` in HUD to verify resolution switching and thermal/CPU headroom. |
| **2b** | **IDR Keyframe Recovery** | Tap **IDR** in HUD (and toggle Wi-Fi briefly). | Stream recovers within `< 500 ms` with no stuck/corrupted macroblocks. | Verify Android `SyntheticH264Encoder` prepends SPS/PPS on every IDR. |
| **2c** | **Multi-Touch Accuracy** | Enable **Touch Dots** in HUD; tap corners, drag, and pinch with 2 fingers. | Touch dots align with finger tips; Pixel app displays normalized `0..65535` coords (`DOWN`/`MOVE`/`PDOWN`/`PUP`/`UP`) with zero browser scroll/zoom interference. | Check `getVideoDisplayRect()` aspect fit if letterboxed. |
| **3a** | **Browser WebAudio (`AudioWorklet`)** | Tap **WebAudio Test** in HUD (tap **Enable Browser Audio** if prompted). Test in Park and Drive. | Clean 3-second test chime plays through Tesla speakers with `underruns: 0`; note whether audio continues or is muted by Tesla OS when shifting into Drive. | If Tesla OS mutes browser audio in Drive, rely on Test 3b (BT HFP SCO) + BT A2DP for navigation/media. |
| **3b** | **BT HFP SCO Navigation Clip** | Tap **HFP SCO Test** in HUD while Tesla plays native Spotify/FM audio. Measure `scoSetupMs`. | Tesla smoothly ducks native audio, plays the full chime without clipping the first syllable (adjust HFP padding `0..800 ms` if clipped), and cleanly restores native audio within 2 s (no phantom call UI). | Tune leading silence padding (`400 ms` default) on Pixel app and re-test. |
| **4a** | **Mic Probe (BT HFP SCO Cabin Mic)** | Tap **Mic (SCO)** in HUD and speak a test phrase; lock Pixel screen and repeat. | Live `rmsDb` responds to voice (>-45 dBFS speaking vs <-60 dBFS quiet); no Android 15/16 `SecurityException` on `microphone` FGS. | Record exact `SecurityException` / OS behavior in smoke report; test 4b fallback. |
| **4b** | **Mic Probe (Pixel Built-In Mic)** | Tap **Mic (Phone)** in HUD and speak; repeat with Pixel screen off. | Live `rmsDb` responds clearly with screen on and off; confirm startup latency `< 300 ms`. | Document whether screen-off mic capture requires active FGS before screen lock. |
| **5** | **Screen-Off Endurance (15-30 min)** | Lock Pixel screen (`Power` button), keep stream active at `1080p60` for 15-30 min. | Steady 60 fps, zero Doze drops, stable Pixel PSS/Heap MB, acceptable battery drain and thermal behavior. | Verify `PARTIAL_WAKE_LOCK`, `WifiLock`, and battery optimization exemption on Pixel. |

---

## Capturing & Archiving Results

1. In the Tesla browser HUD, tap **Download JSON Smoke Report** (or copy telemetry snapshots via the Pixel app).
2. In the Pixel Android app, tap **Export Telemetry JSONL** to save the merged phone + browser telemetry file.
3. Record pass/fail outcomes and measured numbers (`RTT`, `renderFps`, `droppedFrames`, `scoSetupMs`, `HFP padding`, `mic rmsDb`, `PSS MB`) before starting Phase 1 AAP integration.
