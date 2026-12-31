# tesmaps Phase 0 Wire & Cryptography Protocol

Status: Locked for Phase 0 (Day-1 Hardware Smoke Test)
Target: 2026 Tesla Model Y Premium (Juniper, MCU3 AMD Ryzen, Chromium 148) + Stock Pixel 9 Pro XL / Pixel 11 Pro Fold
Transport: Static web client (served by the phone at `https://<name>.duckdns.org:8443/`, or `https://oupadhyay.github.io/tesmaps/` with local-network permission; offline Service Worker) connecting via WebTransport (QUIC/HTTP3) to `https://<ip>:<port>/wt` (default `https://169.254.77.1:4433/wt`, or direct Pixel hotspot IPv4 in No-VPN fallback mode).

---

## 1. Deterministic 13-Day ECDSA P-256 Certificate (`serverCertificateHashes`)

Both the Rust WebTransport server (`native/tesmaps-cert`) and the browser client (`web/src/crypto/cert.ts`) derive the exact same self-signed X.509 v3 DER certificate and SHA-256 hash from a shared one-time pairing secret. No external CA, DNS subdomain, or periodic re-pairing is required.

### 1.1 Inputs & Normalization
- `secretNorm = secret.trim().toUpperCase().replace(/[^A-Z0-9]/g, "")`
- `EPOCH_SECONDS = 1_123_200` (`13 * 86_400` seconds; strictly under Chromium's 14-day maximum for `serverCertificateHashes`).
- `epoch = floor(unixSecs / 1_123_200)`
- `ip`: Canonical IPv4 dotted quad string (for example `"9.9.0.1"` or `"127.0.0.1"`).

### 1.2 Keypair & Serial Derivation
- **Private scalar `d` (32 bytes big-endian)**:
  - Iterate `ctr = 0..255` formatted as ASCII decimal (`"0"`, `"1"`, ...):
  - `digest = SHA256(UTF8("tesmaps-p256-key-v1|" + secretNorm + "|" + epoch + "|" + ip + "|" + ctr))`
  - Interpret `digest` as an unsigned 256-bit big-endian integer `d`.
  - Select the first `ctr` such that `1 <= d < n`, where `n = 0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551`.
  - Public key: 65-byte uncompressed SEC1 point `0x04 || X || Y`.
- **Serial number (16 bytes)**:
  - `s = SHA256(UTF8("tesmaps-serial-v1|" + secretNorm + "|" + epoch + "|" + ip))[0..16]`
  - Force positive fixed-width DER integer: `s[0] = (s[0] & 0x3F) | 0x40` (always encoded as `02 10 <16 bytes>`).

### 1.3 X.509 v3 DER Structure (`TBSCertificate`)
- **Validity**:
  - `notBefore = epoch * 1_123_200`
  - `notAfter = (epoch + 1) * 1_123_200`
  - Encoded as ASN.1 `UTCTime` (`0x17 0x0D`, ASCII `YYMMDDHHMMSSZ` in UTC).
- **`TBSCertificate` fields (fixed length: 274 bytes DER)**:
  1. `version`: `[0] EXPLICIT INTEGER 2` (`A0 03 02 01 02`).
  2. `serialNumber`: `INTEGER` (16 bytes `s`).
  3. `signature`: `SEQUENCE { OID 1.2.840.10045.4.3.2 }` (`ecdsa-with-SHA256`, omit NULL per RFC 5758).
  4. `issuer`: `SEQUENCE { SET { SEQUENCE { OID 2.5.4.3, UTF8String "tesmaps" } } }`.
  5. `validity`: `SEQUENCE { UTCTime(notBefore), UTCTime(notAfter) }`.
  6. `subject`: identical to `issuer`.
  7. `subjectPublicKeyInfo`: `SEQUENCE { SEQUENCE { OID 1.2.840.10045.2.1, OID 1.2.840.10045.3.1.7 }, BIT STRING (0x00 || pubKey65) }`.
  8. `extensions` (`[3] EXPLICIT SEQUENCE`):
     1. `basicConstraints` (`2.5.29.19`), `critical=TRUE` (`01 01 FF`), `OCTET STRING { SEQUENCE {} }`.
     2. `keyUsage` (`2.5.29.15`), `critical=TRUE` (`01 01 FF`), `OCTET STRING { BIT STRING 0x07 0x80 }` (`digitalSignature`).
     3. `extKeyUsage` (`2.5.29.37`), non-critical (omit `critical`), `OCTET STRING { SEQUENCE { OID 1.3.6.1.5.5.7.3.1 } }` (`serverAuth`).
     4. `subjectAltName` (`2.5.29.17`), non-critical (omit `critical`), `OCTET STRING { SEQUENCE { [7] IMPLICIT OCTET STRING <4-byte IPv4> } }` (`87 04 a b c d`).

### 1.4 Signature, Certificate Hash, and 3-Epoch Window
- **Signature**: RFC 6979 deterministic ECDSA-SHA256 over `tbsDer`, low-S normalized (`s <= n / 2`), encoded as canonical DER `SEQUENCE { INTEGER r, INTEGER s }`.
- **Final Certificate DER**: `SEQUENCE { tbsDer, SEQUENCE { OID 1.2.840.10045.4.3.2 }, BIT STRING (0x00 || sigDer) }`.
- **Certificate Hash**: `SHA256(certDer)` (32 bytes).
- **Browser Pinning**: Client passes `[hash(epoch), hash(epoch - 1), hash(epoch + 1)]` in `new WebTransport(url, { serverCertificateHashes })` to absorb clock skew across 13-day boundaries.

### 1.5 Verified Cross-Language Golden Test Vectors

| Parameter | Vector 1 | Vector 2 |
| :--- | :--- | :--- |
| `secret` | `"TESMAPS1"` | `"TESMAPS1"` |
| `epoch` | `1600` (`2026-12-13T00:00:00Z` to `2026-12-26T00:00:00Z`) | `1600` |
| `ip` | `"9.9.0.1"` | `"127.0.0.1"` |
| `tbsDer.length` | `274` bytes | `274` bytes |
| `certDer.length` | `363` bytes | `364` bytes |
| `serial16` | `6e5704e8f560fe8ef897e713b38bcbb1` | `5ddd4ac4bd86fbf70b173abcbad8256d` |
| `pubKey65` | `04763e21c97160603264e759ed0e952ea92a26d397334d5a97f67225ea4bfb6efb28815ae6118517b6236ae8f0f90c6b3dbe92edaef5d7082e240485ccc982e5c4` | `04331992197ab16af4423e46dd1beef13b0fbfdbd9e4f6a92e1a0fc566f7328e451789c07575dae0ea8b746ad6ab225daadaf28c6a39babbb2db1d7037fac13f75` |
| `SHA256(certDer)` | `e114053c394999393da1d8591ef86536df04e02d20db7fb35df62ce732768720` | `b06dea2c2127acaddcfb28ee2978503ac69515c6a501517a70d4749d9f8ca6fc` |

---

## 2. WebTransport Stream Framing

Endpoint: `https://<host>:<port>/wt` (default `https://169.254.77.1:4433/wt`).
Why `169.254.77.1`? Android drops LAN and hotspot packets sent to a `VpnService` address unless the address is link-local, and WebMirror's car tests found that the Tesla browser refuses RFC 1918 addresses. Chromium 147+ Local Network Access (LNA) counts `169.254.0.0/16` as local and requires permission when a public page connects to it, so the phone serves the page itself: local page to local endpoint needs no permission.

### 2.1 Control Bidirectional Stream (Client Opens on `transport.ready`)

All frames in both directions use the 5-byte outer envelope:

```
+--------------+------------------+-----------------------+
| msgType (1B) | payloadLen (4B)  | payload (len bytes)   |
| u8           | u32 LE           |                       |
+--------------+------------------+-----------------------+
```

#### `msgType = 0x01`: UTF-8 JSON Control & Telemetry (Bidirectional)
Payload is a UTF-8 JSON object with a required string `"type"` field:

| `type` | Direction | Key Fields |
| :--- | :--- | :--- |
| `hello` | Client -> Phone | `version: 1`, `client`, `userAgent`, `width`, `height`, `dpr`, `audioMode`, `videoPreset`, `nightMode`, `webCodecs`, `webTransport` |
| `config` | Bidirectional | `audioMode` (`"hfp" \| "web" \| "bt"`), `videoPreset` (`"1080p60" \| "720p60"`), `width`, `height`, `fps`, `nightMode` |
| `idr_request` | Client -> Phone | `reason`, `tsMs` |
| `ping` | Bidirectional | `seq`, `clientTsMs` |
| `pong` | Bidirectional | `seq`, `clientTsMs`, `serverTsMs?`, `videoSeq?` (phone only: `seq` of the last video frame it sent on this link) |
| `phone_status` | Phone -> Client | `thermal` (Android thermal status, 0 to 6). The page offers 720p when it rises |
| `replaced` | Phone -> Client | None. Another page took the stream, so this page must not reconnect by itself |
| `telemetry` | Client -> Phone (1 Hz) | `tsMs`, `link`, `leftUdp`, `rttMs`, `rxFps`, `renderFps`, `rxTotal`, `drawnTotal`, `freezes`, `arrivalGapMs`, `drops`, `bufferedFrames`, `bufferDelayMs`, `touchSendMs`, `codec`, `decodeQueueSize`, `droppedFrames`, `videoWidth`, `videoHeight`, `renderer`, `audioMode`, `audioState`, `audioBufferMs`, `audioUnderruns`, `visibilityState`, `mark?` |
| `smoke_cmd` | Client -> Phone | `cmd`: `"webaudio_test" \| "hfp_test" \| "mic_sco_test" \| "mic_phone_test" \| "set_video"`, plus optional `width`, `height`, `fps`, `streamId`, `durationMs` |
| `smoke_event` | Phone -> Client | `event?`, `cmd?`, `status?`, `detail?`, `scoSetupMs?`, `rmsDb?`, `peakDb?`, `micStartupMs?`, `error?` |

`GET /code.json?auth=<token>` on the page server answers `{"ok":true}` or `{"ok":false}`, with the same token as `/ws`. The page asks after a failed attempt, because a browser does not say why a connection failed.

#### `msgType = 0x02`: Audio PCM Frame (Phone -> Client)
Payload starts with a 16-byte aligned header followed by signed 16-bit little-endian PCM samples:

| Byte Offset | Type | Field |
| :--- | :--- | :--- |
| `0` | `u8` | Magic `0x02` |
| `1` | `u8` | `streamId`: `1 = MEDIA`, `2 = SPEECH`, `3 = SYSTEM` |
| `2` | `u8` | `codec`: `0 = PCM_S16LE` |
| `3` | `u8` | `flags`: `0x01 = DUCK (-12 dB)`, `0x02 = END`, `0x04 = STEREO` |
| `4..7` | `u32 LE` | `sampleRate` (Hz, e.g. `48000` for media, `16000` for speech) |
| `8..15` | `u64 LE` | `timestampUs` |
| `16..` | `i16 LE[]` | Interleaved (if `STEREO`) or mono PCM samples |

#### `msgType = 0x10`: Binary Multi-Touch Event (Client -> Phone)
Payload starts with a 4-byte header followed by `pointerCount` (`1..5`) 8-byte pointer entries:

| Byte Offset | Type | Field |
| :--- | :--- | :--- |
| `0` | `u8` | Magic `0x10` |
| `1` | `u8` | `action`: `0 = DOWN`, `1 = UP`, `2 = MOVE`, `3 = PDOWN`, `4 = PUP`, `5 = CANCEL` |
| `2` | `u8` | `actionIndex` (`0..pointerCount-1`) |
| `3` | `u8` | `pointerCount` (`1..5`) |
| `4 + i*8` | `u16 LE` | `pointerId` |
| `6 + i*8` | `u16 LE` | `xNorm` (`0..65535` normalized to rendered video rect) |
| `8 + i*8` | `u16 LE` | `yNorm` (`0..65535` normalized to rendered video rect) |
| `10 + i*8` | `u16 LE` | `reserved` (`0`) |

### 2.2 Video Unidirectional Stream (Phone Opens Toward Client)

Repeated length-prefixed frames:

```
+------------------+------------------------------------------+
| frameLen (4B)    | videoFrame (frameLen bytes)              |
| u32 LE           | [16B header][raw H.264 Annex-B NALUs]    |
+------------------+------------------------------------------+
```

16-byte aligned `videoFrame` header:

| Byte Offset | Type | Field |
| :--- | :--- | :--- |
| `0` | `u8` | Magic `0x01` |
| `1` | `u8` | `flags`: `0x01 = KEYFRAME`, `0x02 = SPS_PPS_ONLY`, `0x04 = AFTER_HOLD` (the phone held Android Auto back before this frame, so a gap in the timestamps is a freeze and not a still picture) |
| `2..3` | `u16 LE` | `seq` (wrapping frame sequence number) |
| `4..11` | `u64 LE` | `timestampUs` |
| `12..13` | `u16 LE` | `width` (pixels) |
| `14..15` | `u16 LE` | `height` (pixels) |
| `16..` | `u8[]` | Raw H.264 Annex-B NALUs (`00 00 00 01 ...`); SPS+PPS prepended on every IDR |

### 2.3 WebSocket Fallback (`wss://<page host>:8443/ws`)

For networks that block UDP. It uses the page's own origin, port and CA-issued certificate, so section 1 does not apply.

- **Selection**: the page fetches `./transport.json` (`{"transport":"wt"}` or `{"transport":"ws"}`) before every connection attempt. The answer also has `page`, the version of the page in the app (the names of its built script and style). When it differs from the open page, the page checks that it can load the new one and reloads itself, at most once for each version. `flags` lists the changes that the phone turned on for the page (`touch`, `outage`, `heartbeat`); without it all are off. When the app setting changes, a connected client also receives a `config` message with `transport`, and reconnects.
- **Authentication**: `/ws?auth=<hex SHA-256 of "tesmaps-ws-auth-v1|" + secretNorm>`. A wrong value gets HTTP 403.
- **Framing**: each binary message is one payload from section 2.1 or 2.2 without the outer envelope or length prefix. The first byte selects the type: `0x01` video, `0x02` audio, `0x10` touch, `{` JSON.
- **Backpressure**: the phone queues at most 180 video frames. After a dropped frame it sends nothing until the next keyframe. The WebTransport queue follows the same rule.
- **Timeouts**: the client gives up on a connection after 8 s without an opening or without data.
- **Outages** (with the `outage` flag; without it the page gives up after 5 s of silence over UDP and 8 s over TCP): after 0.5 s without data the page pings every 250 ms. After 1.5 s it also asks `transport.json`. No answer means an outage: the page keeps the session for up to 20 s. If the phone answers but the stream stays silent for 0.6 s, the page opens a new UDP session at once. It moves to TCP if that one fails, goes silent again within 30 s, or if video named in `videoSeq` is missing for 5 s.
- **Heartbeat**: the page may send 1-byte datagrams (`0x00`) over WebTransport. The phone ignores them.
- **Replaced page**: the phone closes the old WebSocket with code 4001, which has the same meaning as the `replaced` message.
- **Automatic fallback**: with `wt` selected, the phone's page moves to the WebSocket by itself when UDP cannot connect, when a new UDP session goes silent again (see Outages), or when the frame named in `videoSeq` has not arrived 5 s after the pong. Missing video alone is not a stall, because Android Auto sends no frames for a still picture. The page then stays on TCP. It tries UDP again after a reload, a tap on **Connect**, or a transport selection in the app. If TCP cannot connect either, the attempts alternate.

---

## 3. URL Fragment Overrides (Local Dev & Fast Re-Pairing)

The static client parses URL fragments on load and `hashchange` (never transmitted over HTTP, preserves Service Worker cache keys):

```text
https://oupadhyay.github.io/tesmaps/#code=TESMAPS1&host=127.0.0.1&port=4433&audio=web&video=1080p60&theme=dark
```
