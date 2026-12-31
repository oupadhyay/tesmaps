use serde_json::{json, Value};
use std::f64::consts::PI;
use std::net::{IpAddr, Ipv4Addr};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tesmaps_cert::{current_epoch, generate_epoch_window};
use tesmaps_wt::server::{ServerCallbacks, ServerParams, TesmapsServer};
use tesmaps_wt::wire::{decode_touch_payload, encode_audio_pcm_frame};
use tokio::runtime::Handle as RuntimeHandle;

struct DemoArgs {
    bind: IpAddr,
    port: u16,
    secret: String,
    virtual_ip: Ipv4Addr,
    clip: Option<String>,
    still_after: usize,
    lose_after: usize,
}

fn parse_args() -> DemoArgs {
    let mut bind = IpAddr::V4(Ipv4Addr::LOCALHOST);
    let mut port: u16 = 4433;
    let mut secret = "TESMAPS1".to_string();
    let mut virtual_ip = Ipv4Addr::LOCALHOST;
    let mut virtual_ip_explicit = false;
    let mut clip = None;
    let mut still_after = usize::MAX;
    let mut lose_after = usize::MAX;

    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--bind" => {
                if let Some(v) = args.next() {
                    bind = v.parse().expect("invalid --bind IP");
                }
            }
            "--port" => {
                if let Some(v) = args.next() {
                    port = v.parse().expect("invalid --port");
                }
            }
            "--secret" => {
                if let Some(v) = args.next() {
                    secret = v;
                }
            }
            "--virtual-ip" => {
                if let Some(v) = args.next() {
                    virtual_ip = v.parse().expect("invalid --virtual-ip IPv4");
                    virtual_ip_explicit = true;
                }
            }
            "--clip" => clip = args.next(),
            "--still-after" => {
                if let Some(v) = args.next() {
                    still_after = v.parse().expect("invalid --still-after");
                }
            }
            "--lose-after" => {
                if let Some(v) = args.next() {
                    lose_after = v.parse().expect("invalid --lose-after");
                }
            }
            "--help" | "-h" => {
                eprintln!(
                    "Usage: tesmaps-wt-demo [--bind 127.0.0.1] [--port 4433] [--secret TESMAPS1] [--virtual-ip 127.0.0.1]\n\
                     [--clip <file>]          loop [keyframe u8][length u32 BE][Annex-B] records at 60 fps, 1280x720\n\
                     [--still-after <frames>] stop sending after this many frames, as a still picture does\n\
                     [--lose-after <frames>]  report later frames as sent but do not send them, as a video stall does"
                );
                std::process::exit(0);
            }
            other => {
                eprintln!("Unknown argument: {other}");
                std::process::exit(2);
            }
        }
    }

    if !virtual_ip_explicit {
        if let IpAddr::V4(v4) = bind {
            if !v4.is_unspecified() {
                virtual_ip = v4;
            }
        }
    }

    DemoArgs {
        bind,
        port,
        secret,
        virtual_ip,
        clip,
        still_after,
        lose_after,
    }
}

fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn now_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0)
}

struct DemoCallbacks {
    runtime: RuntimeHandle,
    server: OnceLock<Arc<TesmapsServer>>,
    /// Last video frame accepted for the current client, or -1. Reported in every pong, as the phone does.
    last_video_seq: AtomicI32,
    restart_clip: AtomicBool,
}

fn read_clip(path: &str) -> Vec<(bool, Vec<u8>)> {
    let bytes = std::fs::read(path).expect("cannot read --clip");
    let mut frames = Vec::new();
    let mut rest = &bytes[..];
    while rest.len() >= 5 {
        let size = u32::from_be_bytes([rest[1], rest[2], rest[3], rest[4]]) as usize;
        frames.push((rest[0] == 1, rest[5..5 + size].to_vec()));
        rest = &rest[5 + size..];
    }
    frames
}

/// Sends the clip in a loop. A new client or an IDR request starts it again at its first keyframe.
async fn play_clip(
    callbacks: Arc<DemoCallbacks>,
    frames: Vec<(bool, Vec<u8>)>,
    still_after: usize,
    lose_after: usize,
) {
    let mut ticker = tokio::time::interval(Duration::from_micros(16_667));
    let mut seq: u16 = 0;
    let mut sent = 0usize;
    loop {
        ticker.tick().await;
        if callbacks.restart_clip.swap(false, Ordering::Relaxed) {
            sent = 0;
        }
        if sent >= still_after {
            continue;
        }
        let (is_keyframe, data) = &frames[sent % frames.len()];
        let mut frame = vec![0x01, u8::from(*is_keyframe)];
        frame.extend_from_slice(&seq.to_le_bytes());
        frame.extend_from_slice(&now_micros().to_le_bytes());
        frame.extend_from_slice(&1280u16.to_le_bytes());
        frame.extend_from_slice(&720u16.to_le_bytes());
        frame.extend_from_slice(data);
        let Some(server) = callbacks.server.get() else {
            continue;
        };
        if sent >= lose_after || server.send_video(frame, *is_keyframe) {
            callbacks
                .last_video_seq
                .store(i32::from(seq), Ordering::Relaxed);
        }
        seq = seq.wrapping_add(1);
        sent += 1;
    }
}

impl DemoCallbacks {
    fn send_json(&self, val: &Value) {
        if let Some(srv) = self.server.get() {
            if let Ok(bytes) = serde_json::to_vec(val) {
                let _ = srv.send_control(bytes);
            }
        }
    }

    fn spawn_webaudio_test(&self) {
        let Some(srv) = self.server.get().cloned() else {
            return;
        };
        self.runtime.spawn(async move {
            let sample_rate: u32 = 48_000;
            let chunk_ms: u64 = 20;
            let frames_per_chunk: usize = (sample_rate as usize * chunk_ms as usize) / 1000; // 960 stereo frames
            let total_chunks: usize = 75; // 1.5 seconds
            let start_us = now_micros();

            let start_evt = json!({
                "type": "smoke_event",
                "cmd": "webaudio_test",
                "status": "started",
                "sampleRate": sample_rate,
                "channels": 2,
                "durationMs": total_chunks as u64 * chunk_ms,
            });
            if let Ok(bytes) = serde_json::to_vec(&start_evt) {
                let _ = srv.send_control(bytes);
            }

            println!(
                "[demo] streaming {total_chunks} x {chunk_ms}ms 48kHz stereo PCM chunks (webaudio_test)..."
            );

            let mut ticker = tokio::time::interval(Duration::from_millis(chunk_ms));
            let mut global_sample: usize = 0;
            let total_samples = total_chunks * frames_per_chunk;

            for chunk_idx in 0..total_chunks {
                ticker.tick().await;

                // 3-step pleasant chime: 440 Hz -> 554.37 Hz (C#5) -> 659.25 Hz (E5)
                let freq = if chunk_idx < 25 {
                    440.0
                } else if chunk_idx < 50 {
                    554.37
                } else {
                    659.25
                };

                let mut pcm = Vec::with_capacity(frames_per_chunk * 4);
                for _ in 0..frames_per_chunk {
                    let t = global_sample as f64 / sample_rate as f64;
                    // Smooth fade-in/out envelope to prevent clicks.
                    let env = if global_sample < 960 {
                        global_sample as f64 / 960.0
                    } else if global_sample + 960 > total_samples {
                        (total_samples - global_sample) as f64 / 960.0
                    } else {
                        1.0
                    };
                    let l_f = (2.0 * PI * freq * t).sin() * 0.25 * env;
                    // Slight harmonic shimmer on right channel to confirm stereo separation.
                    let r_f = (2.0 * PI * (freq * 1.005) * t).sin() * 0.25 * env;
                    let l = (l_f * 32767.0).clamp(-32768.0, 32767.0) as i16;
                    let r = (r_f * 32767.0).clamp(-32768.0, 32767.0) as i16;
                    pcm.extend_from_slice(&l.to_le_bytes());
                    pcm.extend_from_slice(&r.to_le_bytes());
                    global_sample += 1;
                }

                let is_last = chunk_idx + 1 == total_chunks;
                let flags: u8 = if is_last { 0x04 | 0x02 } else { 0x04 }; // STEREO (+ END on last)
                let ts_us = start_us + (chunk_idx as u64 * chunk_ms * 1000);
                let frame = encode_audio_pcm_frame(1, flags, sample_rate, ts_us, &pcm);
                if !srv.send_audio(frame) {
                    println!("[demo] webaudio_test stopped early (client disconnected or audio queue full)");
                    return;
                }
            }

            let done_evt = json!({
                "type": "smoke_event",
                "cmd": "webaudio_test",
                "status": "completed",
                "chunksSent": total_chunks,
            });
            if let Ok(bytes) = serde_json::to_vec(&done_evt) {
                let _ = srv.send_control(bytes);
            }
            println!("[demo] webaudio_test completed ({total_chunks} chunks sent)");
        });
    }
}

impl ServerCallbacks for DemoCallbacks {
    fn on_client_connected(&self, remote_addr: &str) {
        println!("[demo] client connected: {remote_addr}");
        self.last_video_seq.store(-1, Ordering::Relaxed);
        self.restart_clip.store(true, Ordering::Relaxed);
        self.send_json(&json!({
            "type": "config",
            "server": "tesmaps-wt-demo",
            "version": "phase0",
            "audioSampleRate": 48000,
            "channels": 2,
        }));
    }

    fn on_client_disconnected(&self, reason: &str) {
        println!("[demo] client disconnected: {reason}");
    }

    fn on_control_message(&self, json_utf8: &[u8]) {
        let text = String::from_utf8_lossy(json_utf8);
        println!("[demo] control <= {text}");

        let Ok(val) = serde_json::from_slice::<Value>(json_utf8) else {
            return;
        };
        let msg_type = val.get("type").and_then(Value::as_str).unwrap_or("");
        match msg_type {
            "ping" => {
                let now = now_millis();
                let mut pong = json!({
                    "type": "pong",
                    "serverTsMs": now,
                    "serverTs": now,
                });
                if let (Some(dst), Some(src)) = (pong.as_object_mut(), val.as_object()) {
                    for key in ["seq", "clientTsMs", "ts", "t", "clientTs", "id"] {
                        if let Some(v) = src.get(key) {
                            dst.insert(key.to_string(), v.clone());
                        }
                    }
                }
                let video_seq = self.last_video_seq.load(Ordering::Relaxed);
                if video_seq >= 0 {
                    pong["videoSeq"] = json!(video_seq);
                }
                self.send_json(&pong);
            }
            "hello" => {
                self.send_json(&json!({
                    "type": "smoke_event",
                    "event": "hello_ack",
                    "server": "tesmaps-wt-demo",
                    "serverTs": now_millis(),
                }));
            }
            "idr_request" => {
                println!("[demo] idr_request received");
                self.restart_clip.store(true, Ordering::Relaxed);
                self.send_json(&json!({
                    "type": "smoke_event",
                    "event": "idr_ack",
                    "serverTs": now_millis(),
                }));
            }
            "smoke_cmd" => {
                let cmd = val.get("cmd").and_then(Value::as_str).unwrap_or("");
                match cmd {
                    "webaudio_test" => self.spawn_webaudio_test(),
                    other => {
                        println!("[demo] smoke_cmd '{other}' acknowledged (desktop demo)");
                        self.send_json(&json!({
                            "type": "smoke_event",
                            "cmd": other,
                            "status": "desktop_demo_ack",
                            "serverTs": now_millis(),
                        }));
                    }
                }
            }
            _ => {}
        }
    }

    fn on_touch_event(&self, touch_bytes: &[u8]) {
        if let Some(ev) = decode_touch_payload(touch_bytes) {
            let pts: Vec<String> = ev
                .pointers
                .iter()
                .map(|p| {
                    format!(
                        "id={} ({:.3},{:.3})",
                        p.pointer_id,
                        p.x_norm as f32 / 65535.0,
                        p.y_norm as f32 / 65535.0
                    )
                })
                .collect();
            println!(
                "[demo] touch <= action={} idx={} ptrs=[{}]",
                ev.action,
                ev.action_index,
                pts.join(", ")
            );
        } else {
            println!("[demo] touch <= raw {} bytes", touch_bytes.len());
        }
    }

    fn on_server_error(&self, message: &str) {
        eprintln!("[demo] server error: {message}");
    }
}

#[tokio::main]
async fn main() {
    let args = parse_args();
    let epoch = current_epoch();
    let certs = generate_epoch_window(&args.secret, epoch, args.virtual_ip)
        .expect("failed to generate deterministic certs");

    println!("=== tesmaps-wt-demo ===");
    println!("Bind       : {}:{}", args.bind, args.port);
    println!("Endpoint   : https://{}:{}/wt", args.virtual_ip, args.port);
    println!("Secret     : {}", certs[0].secret_norm);
    println!(
        "Epoch      : {} (notBefore={}, notAfter={})",
        certs[0].epoch, certs[0].not_before_unix, certs[0].not_after_unix
    );
    for (label, cert) in [
        ("current", &certs[0]),
        ("prev   ", &certs[1]),
        ("next   ", &certs[2]),
    ] {
        println!(
            "Cert [{label} ep={}]: sha256={}",
            cert.epoch,
            cert.sha256_hex()
        );
    }
    println!(
        "Web URL    : http://localhost:5173/#code={}&host={}&port={}",
        certs[0].secret_norm, args.virtual_ip, args.port
    );

    let callbacks = Arc::new(DemoCallbacks {
        runtime: RuntimeHandle::current(),
        server: OnceLock::new(),
        last_video_seq: AtomicI32::new(-1),
        restart_clip: AtomicBool::new(false),
    });

    let params = ServerParams {
        bind_ip: args.bind,
        port: args.port,
        secret: args.secret,
        virtual_ip: args.virtual_ip,
        epoch_provider: None,
        rollover_check_interval: Duration::from_secs(30),
        options: Default::default(),
    };

    let server = Arc::new(
        TesmapsServer::start_on_handle(RuntimeHandle::current(), params, callbacks.clone())
            .expect("failed to start tesmaps-wt server"),
    );
    let _ = callbacks.server.set(Arc::clone(&server));
    if let Some(path) = &args.clip {
        tokio::spawn(play_clip(
            callbacks.clone(),
            read_clip(path),
            args.still_after,
            args.lose_after,
        ));
    }

    println!(
        "[demo] listening on https://{}/wt (Ctrl+C to stop)",
        server.local_addr()
    );

    let _ = tokio::signal::ctrl_c().await;
    println!("[demo] shutting down...");
    server.stop_async().await;
}
