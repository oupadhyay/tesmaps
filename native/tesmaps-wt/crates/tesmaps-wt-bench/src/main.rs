//! Measures how old the picture in the car is, over a simulated Wi-Fi link that goes away as the real one does.
//!
//!   source (Android Auto model) -> TesmapsServer -> UDP relay (radio model) -> WebTransport client (the car)
//!
//! The server runs in its own process so that its CPU time can be told apart. Same seed, same radio.
//!
//! The radio model follows the car logs of 2026-12-26 and 2026-12-28: many short pauses, and 2 to 11 pauses a minute
//! that leave the picture still for more than 250 ms, at any bitrate. What the logs cannot show is whether packets
//! sent during a pause arrive late or never, so `--radio hold` and `--radio lossy` are the two ends of that.

use std::collections::VecDeque;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};
use tesmaps_cert::{current_epoch, generate_epoch_window};
use tesmaps_wt::server::{ServerCallbacks, ServerParams, TesmapsServer};
use tesmaps_wt::wire::{read_control_frame, write_control_frame, MSG_TYPE_CONTROL_JSON};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};
use tokio::net::UdpSocket;
use tokio::time::Instant;
use wtransport::tls::Sha256Digest;
use wtransport::{ClientConfig, Endpoint};

const SECRET: &str = "TESMAPS1";
/// Android Auto's `max_unacked` as `AapSession` sets it.
const AAP_WINDOW: i64 = 10;
/// Dropping a frame makes the phone restart Android Auto's video: no picture for this long (car logs).
const RESTART_MS: u64 = 900;

fn now_us() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_micros() as u64
}

fn option(name: &str) -> Option<String> {
    let args: Vec<String> = std::env::args().collect();
    args.iter().position(|a| a == name).and_then(|i| args.get(i + 1).cloned())
}

fn number(name: &str, default: u64) -> u64 {
    option(name).map_or(default, |v| v.parse().unwrap_or_else(|_| panic!("invalid {name}")))
}

/// SplitMix64: small, seedable, and the same on every machine.
struct Random(u64);

impl Random {
    fn next(&mut self) -> f64 {
        self.0 = self.0.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = self.0;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        ((z ^ (z >> 31)) >> 11) as f64 / (1u64 << 53) as f64
    }
    fn between(&mut self, low: f64, high: f64) -> f64 {
        low + (high - low) * self.next()
    }
    fn exponential(&mut self, mean: f64) -> f64 {
        -mean * (1.0 - self.next()).ln()
    }
}

fn main() {
    let role = std::env::args().nth(1).unwrap_or_default();
    let runtime = tokio::runtime::Builder::new_multi_thread().worker_threads(2).enable_all().build().unwrap();
    match role.as_str() {
        "run" => runtime.block_on(run()),
        "server" => serve(),
        _ => {
            eprintln!(
                "Usage: tesmaps-wt-bench run [--radio clean|hold|lossy] [--seed 1] [--seconds 60] [--kbps 8000] [--fps 60] [--loss 0] [--flow]\n\
                 --loss  share of the packets that get lost at random, on top of the pauses, e.g. 0.05\n\
                 --flow  the source waits for on_video_delivered before it frees Android Auto's window\n\
                 Prints one JSON line. Times are ms from the source's timestamp to the last byte in the car."
            );
            std::process::exit(2);
        }
    }
}

// ---------------------------------------------------------------- phone process

struct Phone {
    connected: AtomicBool,
    unacked: AtomicI64,
    flow: bool,
    server: Mutex<Option<Arc<TesmapsServer>>>,
}

impl ServerCallbacks for Phone {
    fn on_client_connected(&self, _remote_addr: &str) {
        self.unacked.store(0, Ordering::SeqCst);
        self.connected.store(true, Ordering::SeqCst);
    }
    fn on_client_disconnected(&self, _reason: &str) {
        self.connected.store(false, Ordering::SeqCst);
    }
    fn on_control_message(&self, json_utf8: &[u8]) {
        // The page's ping, answered as the phone does.
        if let Some(server) = self.server.lock().unwrap().as_ref() {
            server.send_control(json_utf8.to_vec());
        }
    }
    fn on_touch_event(&self, _touch_bytes: &[u8]) {}
    fn on_server_error(&self, message: &str) {
        eprintln!("server error: {message}");
    }
    fn on_video_delivered(&self, frames: u32) {
        if self.flow {
            self.unacked.fetch_sub(i64::from(frames), Ordering::SeqCst);
        }
    }
}

/// Android Auto as far as the logs show it: one frame per tick, sizes that vary, a keyframe each minute and after a
/// restart, and no new frame while its window is full.
fn serve() {
    let flow = std::env::args().any(|a| a == "--flow");
    let (fps, kbps, seconds) = (number("--fps", 60), number("--kbps", 8000), number("--seconds", 60));
    let phone = Arc::new(Phone {
        connected: AtomicBool::new(false),
        unacked: AtomicI64::new(0),
        flow,
        server: Mutex::new(None),
    });
    let params = ServerParams::from_strings("127.0.0.1", 0, SECRET.into(), "127.0.0.1").unwrap();
    let server = Arc::new(TesmapsServer::start_owned(params, phone.clone()).expect("start server"));
    *phone.server.lock().unwrap() = Some(server.clone());
    println!("{}", server.local_addr().port());

    while !phone.connected.load(Ordering::SeqCst) {
        std::thread::sleep(Duration::from_millis(5));
    }
    std::thread::sleep(Duration::from_millis(200));
    let mut random = Random(number("--seed", 1) ^ 0x5EED);
    let mean = kbps as f64 * 125.0 / fps as f64;
    let (mut seq, mut made, mut dropped, mut withheld, mut restarts) = (0u16, 0u64, 0u64, 0u64, 0u64);
    let mut key_next = true;
    let mut last_key = std::time::Instant::now();
    let cpu_before = cpu_us();
    let start = std::time::Instant::now();
    let mut tick = 0u32;
    while start.elapsed() < Duration::from_secs(seconds) {
        tick += 1;
        let due = Duration::from_micros(1_000_000 / fps) * tick;
        if let Some(wait) = due.checked_sub(start.elapsed()) {
            std::thread::sleep(wait);
        }
        if phone.unacked.load(Ordering::SeqCst) >= AAP_WINDOW {
            withheld += 1;
            continue;
        }
        let key = std::mem::take(&mut key_next) || last_key.elapsed() > Duration::from_secs(60);
        let size = if key { mean * 12.0 } else { mean * (0.35 + random.exponential(0.6)).min(5.0) } as usize;
        let mut frame = vec![0x5A; 16 + size.max(64)];
        frame[0] = 0x01;
        frame[1] = u8::from(key);
        frame[2..4].copy_from_slice(&seq.to_le_bytes());
        frame[4..12].copy_from_slice(&now_us().to_le_bytes());
        seq = seq.wrapping_add(1);
        made += 1;
        if key {
            last_key = std::time::Instant::now();
        }
        if server.send_video(frame, key) {
            if flow {
                phone.unacked.fetch_add(1, Ordering::SeqCst);
            }
        } else {
            dropped += 1;
            restarts += 1;
            std::thread::sleep(Duration::from_millis(RESTART_MS));
            tick = (start.elapsed().as_micros() as u64 * fps / 1_000_000) as u32;
            key_next = true;
        }
    }
    let cpu = cpu_us() - cpu_before;
    println!(
        "{}",
        serde_json::json!({
            "made": made, "dropped": dropped, "withheld": withheld, "restarts": restarts,
            "cpuUsPerFrame": cpu as f64 / made.max(1) as f64,
        })
    );
    // Let the last frames arrive.
    std::thread::sleep(Duration::from_millis(1500));
    server.stop();
}

fn cpu_us() -> u64 {
    // SAFETY: getrusage only writes to the struct that it gets.
    let usage = unsafe {
        let mut usage: libc::rusage = std::mem::zeroed();
        libc::getrusage(libc::RUSAGE_SELF, &mut usage);
        usage
    };
    let us = |t: libc::timeval| t.tv_sec as u64 * 1_000_000 + t.tv_usec as u64;
    us(usage.ru_utime) + us(usage.ru_stime)
}

// ---------------------------------------------------------------- radio

/// When the radio is away, as [from, to) in ms.
fn pauses(kind: &str, seed: u64, seconds: u64) -> Vec<(f64, f64)> {
    let mut random = Random(seed);
    let mut all = Vec::new();
    if kind == "clean" {
        return all;
    }
    let mut at = 1500.0;
    while at < seconds as f64 * 1000.0 {
        let length = if random.next() < 0.13 {
            // A long one: median about 230 ms, a few near 1 s.
            (120.0 + random.exponential(160.0)).min(1000.0)
        } else {
            random.between(25.0, 90.0)
        };
        all.push((at, at + length));
        at += length + 60.0 + random.exponential(800.0);
    }
    all
}

#[derive(Default)]
struct RadioStats {
    lost: AtomicU64,
    down_bytes: AtomicU64,
    down_packets: AtomicU64,
    up_packets: AtomicU64,
}

const BYTES_PER_MS: f64 = 5000.0; // 40 Mbit/s
const DELAY_MS: f64 = 2.0;

/// One direction: a queue in front of a radio with a fixed rate, 2 ms of delay and pauses.
async fn relay_direction(
    mut input: tokio::sync::mpsc::UnboundedReceiver<Vec<u8>>,
    output: impl Fn(Vec<u8>),
    pauses: Arc<Vec<(f64, f64)>>,
    lossy: bool,
    mut lost_at_random: impl FnMut() -> bool,
    start: Instant,
    stats: Arc<RadioStats>,
) {
    const QUEUE_PACKETS: usize = 600;
    let mut queue: VecDeque<(f64, Vec<u8>)> = VecDeque::new();
    let mut next_pause = 0;
    let mut free_at = 0.0f64;
    loop {
        let now = start.elapsed().as_secs_f64() * 1000.0;
        while next_pause < pauses.len() && pauses[next_pause].1 <= now {
            next_pause += 1;
        }
        let away = pauses.get(next_pause).filter(|p| p.0 <= now).map(|p| p.1);
        let ready = queue.front().map(|(at, _)| away.unwrap_or(0.0).max(at + DELAY_MS).max(free_at));
        if ready.is_some_and(|at| at <= now) {
            let (_, packet) = queue.pop_front().unwrap();
            free_at = free_at.max(now - 1.0) + packet.len() as f64 / BYTES_PER_MS;
            output(packet);
            continue;
        }
        let wake = ready.unwrap_or(now + 1000.0).min(now + 1000.0);
        tokio::select! {
            packet = input.recv() => {
                let Some(packet) = packet else { return };
                let now = start.elapsed().as_secs_f64() * 1000.0;
                let away = pauses.iter().skip(next_pause).take(2).any(|p| p.0 <= now && now < p.1);
                if queue.len() >= QUEUE_PACKETS || (lossy && away) || lost_at_random() {
                    stats.lost.fetch_add(1, Ordering::Relaxed);
                } else {
                    queue.push_back((now, packet));
                }
            }
            _ = tokio::time::sleep_until(start + Duration::from_secs_f64(wake / 1000.0)) => {}
        }
    }
}

fn random_loss(share: f64, seed: u64) -> impl FnMut() -> bool {
    let mut random = Random(seed);
    move || random.next() < share
}

async fn start_relay(server: SocketAddr, kind: &str, seed: u64, seconds: u64) -> (SocketAddr, Arc<RadioStats>) {
    let front = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    let back = Arc::new(UdpSocket::bind("127.0.0.1:0").await.unwrap());
    back.connect(server).await.unwrap();
    let address = front.local_addr().unwrap();
    let car: Arc<Mutex<Option<SocketAddr>>> = Arc::default();
    let stats = Arc::new(RadioStats::default());
    let plan = Arc::new(pauses(kind, seed, seconds));
    let lossy = kind == "lossy";
    let loss: f64 = option("--loss").map_or(0.0, |v| v.parse().expect("invalid --loss"));
    let start = Instant::now();

    let (up_tx, up_rx) = tokio::sync::mpsc::unbounded_channel();
    let (down_tx, down_rx) = tokio::sync::mpsc::unbounded_channel();
    let (reader, known, counted) = (front.clone(), car.clone(), stats.clone());
    tokio::spawn(async move {
        let mut buffer = vec![0u8; 65536];
        while let Ok((n, from)) = reader.recv_from(&mut buffer).await {
            *known.lock().unwrap() = Some(from);
            counted.up_packets.fetch_add(1, Ordering::Relaxed);
            let _ = up_tx.send(buffer[..n].to_vec());
        }
    });
    let (reader, counted) = (back.clone(), stats.clone());
    tokio::spawn(async move {
        let mut buffer = vec![0u8; 65536];
        loop {
            // A connected UDP socket reports an earlier send error here; only a closed one ends the relay.
            let Ok(n) = reader.recv(&mut buffer).await else {
                tokio::time::sleep(Duration::from_millis(1)).await;
                continue;
            };
            counted.down_packets.fetch_add(1, Ordering::Relaxed);
            counted.down_bytes.fetch_add(n as u64, Ordering::Relaxed);
            if down_tx.send(buffer[..n].to_vec()).is_err() {
                return;
            }
        }
    });
    tokio::spawn(relay_direction(
        up_rx,
        move |p| {
            let _ = back.try_send(&p);
        },
        plan.clone(),
        lossy,
        random_loss(loss, seed ^ 0x10C5),
        start,
        stats.clone(),
    ));
    tokio::spawn(relay_direction(
        down_rx,
        move |p| {
            if let Some(car) = *car.lock().unwrap() {
                let _ = front.try_send_to(&p, car);
            }
        },
        plan,
        lossy,
        random_loss(loss, seed ^ 0x10C6),
        start,
        stats.clone(),
    ));
    (address, stats)
}

// ---------------------------------------------------------------- car

fn percentile(sorted: &[f64], p: f64) -> f64 {
    sorted.get(((sorted.len() as f64 * p) as usize).min(sorted.len().saturating_sub(1))).copied().unwrap_or(f64::NAN)
}

/// The staleness if every frame made during a pause arrived the moment the radio is back. No software can do better.
fn ideal_staleness(pauses: &[(f64, f64)], fps: u64, seconds: u64) -> Vec<f64> {
    const LINK_MS: f64 = 2.5;
    let period = 1000.0 / fps as f64;
    let mut stale = Vec::new();
    for ms in 0..seconds * 1000 {
        let at = ms as f64;
        // Nothing arrives during a pause, so the newest picture dates from before it.
        let arrived_until = pauses.iter().find(|p| p.0 <= at && at < p.1).map_or(at, |p| p.0);
        let newest = (((arrived_until - LINK_MS) / period).floor() * period).max(0.0);
        stale.push(at - newest);
    }
    stale.sort_by(f64::total_cmp);
    stale
}

/// `ideal_staleness` lets a whole backlog arrive at once. A radio of 40 Mbit/s needs time for it, so this is the bound
/// for a sender that must deliver every frame (H.264 needs them all): the same frames, first in first out, each byte
/// sent once. `frames` are (made, bytes), in ms since the radio started.
fn bound_staleness(frames: &[(f64, usize)], pauses: &[(f64, f64)]) -> Vec<f64> {
    // What QUIC puts into and around it in a packet of 1452 bytes.
    const PAYLOAD: usize = 1415;
    const OVERHEAD: usize = 37;
    let mut free_at = 0.0f64;
    let mut arrivals = Vec::new();
    for (made, bytes) in frames {
        let packets = bytes.div_ceil(PAYLOAD);
        let packet_ms = (bytes + OVERHEAD * packets) as f64 / packets as f64 / BYTES_PER_MS;
        let mut at = 0.0;
        for _ in 0..packets {
            at = free_at.max(made + DELAY_MS);
            at = pauses.iter().find(|p| p.0 <= at && at < p.1).map_or(at, |p| p.1);
            free_at = at + packet_ms;
        }
        arrivals.push((at, *made));
    }
    let (Some(first), Some(last)) = (arrivals.first().copied(), arrivals.last().copied()) else { return Vec::new() };
    let mut stale = Vec::new();
    let mut next = 0;
    let mut at = first.0;
    while at < last.0 {
        while next + 1 < arrivals.len() && arrivals[next + 1].0 <= at {
            next += 1;
        }
        stale.push(at - arrivals[next].1);
        at += 1.0;
    }
    stale.sort_by(f64::total_cmp);
    stale
}

fn round(value: f64) -> f64 {
    (value * 10.0).round() / 10.0
}

async fn run() {
    let radio = option("--radio").unwrap_or_else(|| "hold".into());
    assert!(["clean", "hold", "lossy"].contains(&radio.as_str()), "invalid --radio");
    let (seed, seconds) = (number("--seed", 1), number("--seconds", 60));
    let flow = std::env::args().any(|a| a == "--flow");

    let mut child = tokio::process::Command::new(std::env::current_exe().unwrap())
        .arg("server")
        .args(std::env::args().skip(2))
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let mut lines = BufReader::new(child.stdout.take().unwrap()).lines();
    let port: u16 = lines.next_line().await.unwrap().unwrap().parse().unwrap();
    let radio_start = now_us();
    let (relay, stats) = start_relay(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port), &radio, seed, seconds).await;

    let hashes = generate_epoch_window(SECRET, current_epoch(), Ipv4Addr::LOCALHOST).unwrap();
    let config = ClientConfig::builder()
        .with_bind_default()
        .with_server_certificate_hashes(hashes.iter().map(|c| Sha256Digest::new(c.sha256_hash)))
        .build();
    let endpoint = Endpoint::client(config).unwrap();
    let connection = endpoint.connect(format!("https://127.0.0.1:{}/wt", relay.port())).await.expect("connect");
    let (mut send, mut receive) = connection.open_bi().await.unwrap().await.unwrap();

    // The page's ping, every 250 ms instead of 2 s to get enough samples.
    let rtts: Arc<Mutex<Vec<f64>>> = Arc::default();
    tokio::spawn(async move {
        loop {
            let ping = format!("{{\"type\":\"ping\",\"ts\":{}}}", now_us());
            if write_control_frame(&mut send, MSG_TYPE_CONTROL_JSON, ping.as_bytes()).await.is_err() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    });
    let samples = rtts.clone();
    tokio::spawn(async move {
        while let Ok(Some((_, body))) = read_control_frame(&mut receive).await {
            let sent = serde_json::from_slice::<serde_json::Value>(&body).ok().and_then(|v| v["ts"].as_u64());
            if let Some(sent) = sent {
                samples.lock().unwrap().push((now_us() - sent) as f64 / 1000.0);
            }
        }
    });

    let frames: Arc<Mutex<Vec<(u64, u64, usize)>>> = Arc::default(); // (made, arrived, bytes)
    let arrived = frames.clone();
    tokio::spawn(async move {
        // The server may use one stream for all frames or one for each.
        while let Ok(mut stream) = connection.accept_uni().await {
            let arrived = arrived.clone();
            tokio::spawn(async move {
                let mut length = [0u8; 4];
                while stream.read_exact(&mut length).await.is_ok() {
                    let mut body = vec![0u8; u32::from_le_bytes(length) as usize];
                    if stream.read_exact(&mut body).await.is_err() {
                        return;
                    }
                    let made = u64::from_le_bytes(body[4..12].try_into().unwrap());
                    arrived.lock().unwrap().push((made, now_us(), body.len()));
                }
            });
        }
    });

    let phone: serde_json::Value = serde_json::from_str(&lines.next_line().await.unwrap().expect("server result")).unwrap();
    tokio::time::sleep(Duration::from_millis(1200)).await;
    let mut rest = Vec::new();
    let _ = lines.get_mut().read_to_end(&mut rest).await;
    let _ = child.wait().await;

    let mut frames = frames.lock().unwrap().clone();
    frames.sort_unstable();
    let mut ages: Vec<f64> = frames.iter().map(|(made, at, _)| (at - made) as f64 / 1000.0).collect();
    ages.sort_by(f64::total_cmp);

    // What the driver sees: at each ms, how old is the newest picture in the car?
    let mut by_arrival: Vec<(u64, u64)> = frames.iter().map(|(made, at, _)| (*at, *made)).collect();
    by_arrival.sort_unstable();
    let mut stale = Vec::new();
    let mut newest = 0;
    let mut next = 0;
    let mut freezes = 0;
    if let (Some(first), Some(last)) = (by_arrival.first(), by_arrival.last()) {
        for at in (first.0..last.0).step_by(1000) {
            while next < by_arrival.len() && by_arrival[next].0 <= at {
                newest = newest.max(by_arrival[next].1);
                next += 1;
            }
            stale.push((at - newest.min(at)) as f64 / 1000.0);
        }
        freezes = by_arrival.windows(2).filter(|w| w[1].0 - w[0].0 > 200_000).count();
    }
    stale.sort_by(f64::total_cmp);
    let plan = pauses(&radio, seed, seconds);
    let ideal = ideal_staleness(&plan, number("--fps", 60), seconds);
    let made: Vec<(f64, usize)> =
        frames.iter().map(|(made, _, bytes)| ((made - radio_start) as f64 / 1000.0, *bytes)).collect();
    let bound = bound_staleness(&made, &plan);
    let mut rtts = rtts.lock().unwrap().clone();
    rtts.sort_by(f64::total_cmp);
    let mut result = serde_json::json!({
        "radio": radio, "seed": seed, "flow": flow,
        "arrived": frames.len(),
        "ageP50": round(percentile(&ages, 0.5)), "ageP95": round(percentile(&ages, 0.95)),
        "ageP99": round(percentile(&ages, 0.99)), "ageMax": round(percentile(&ages, 1.0)),
        "staleP50": round(percentile(&stale, 0.5)), "staleP95": round(percentile(&stale, 0.95)),
        "staleP99": round(percentile(&stale, 0.99)),
        "idealP50": round(percentile(&ideal, 0.5)), "idealP95": round(percentile(&ideal, 0.95)),
        "idealP99": round(percentile(&ideal, 0.99)),
        "boundP50": round(percentile(&bound, 0.5)), "boundP95": round(percentile(&bound, 0.95)),
        "boundP99": round(percentile(&bound, 0.99)),
        "freezesPerMin": round(freezes as f64 * 60.0 / seconds as f64),
        "rttP50": round(percentile(&rtts, 0.5)), "rttP95": round(percentile(&rtts, 0.95)),
        "lostPackets": stats.lost.load(Ordering::Relaxed),
        "downPackets": stats.down_packets.load(Ordering::Relaxed), "upPackets": stats.up_packets.load(Ordering::Relaxed),
        "downMB": round(stats.down_bytes.load(Ordering::Relaxed) as f64 / 1e6),
    });
    for (key, value) in phone.as_object().unwrap() {
        result[key] = value.as_f64().filter(|_| value.is_f64()).map_or(value.clone(), |v| round(v).into());
    }
    println!("{result}");
}
