//! End-to-end tests of `TesmapsServer` over a lossy/pausing UDP relay: verifies Hotspot mode
//! radio-pause recovery, flow-control backpressure without frame refusals, fast handshake under
//! initial packet loss, and exact-once `on_video_delivered` reporting across congestion modes.

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tesmaps_wt::server::{
    CongestionMode, NetworkOptions, ServerCallbacks, ServerParams, TesmapsServer,
};
use tokio::net::UdpSocket;
use tokio::time::{sleep, Instant};
use wtransport::tls::Sha256Digest;
use wtransport::{ClientConfig, Connection, Endpoint};

const SECRET: &str = "TESMAPS1";
/// Measured on a phone: after a while Android Auto no longer waits for its window, and sends ~8 fps.
const IMPATIENT: Duration = Duration::from_millis(125);
const FRAME: Duration = Duration::from_micros(16_667);

#[derive(Default)]
struct Phone {
    connected: AtomicBool,
    unacked: AtomicI64,
    delivered: AtomicU32,
}

impl ServerCallbacks for Phone {
    fn on_client_connected(&self, _remote_addr: &str) {
        self.connected.store(true, Ordering::SeqCst);
    }
    fn on_client_disconnected(&self, _reason: &str) {}
    fn on_control_message(&self, _json_utf8: &[u8]) {}
    fn on_touch_event(&self, _touch_bytes: &[u8]) {}
    fn on_server_error(&self, message: &str) {
        panic!("{message}");
    }
    fn on_video_delivered(&self, frames: u32) {
        self.delivered.fetch_add(frames, Ordering::SeqCst);
        self.unacked.fetch_sub(i64::from(frames), Ordering::SeqCst);
    }
}

/// Passes packets both ways, dropping all packets while `away` is true and the first `lost`
/// server-to-client packets.
async fn relay(server: SocketAddr, away: Arc<AtomicBool>, mut lost: u32) -> SocketAddr {
    let front = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    let back = UdpSocket::bind("127.0.0.1:0").await.unwrap();
    back.connect(server).await.unwrap();
    let address = front.local_addr().unwrap();
    tokio::spawn(async move {
        let (mut up, mut down) = ([0u8; 2048], [0u8; 2048]);
        let mut car = None;
        loop {
            tokio::select! {
                Ok((n, from)) = front.recv_from(&mut up) => {
                    car = Some(from);
                    if !away.load(Ordering::SeqCst) { let _ = back.send(&up[..n]).await; }
                }
                Ok(n) = back.recv(&mut down) => {
                    if lost > 0 {
                        lost -= 1;
                    } else if let (Some(car), false) = (car, away.load(Ordering::SeqCst)) {
                        let _ = front.send_to(&down[..n], car).await;
                    }
                }
            }
        }
    });
    address
}

struct Rig {
    phone: Arc<Phone>,
    server: TesmapsServer,
    away: Arc<AtomicBool>,
    /// (frame number, arrival)
    arrived: Arc<Mutex<Vec<(u32, Instant)>>>,
    _car: Arc<Connection>,
}

async fn rig() -> Rig {
    rig_with(
        0,
        NetworkOptions {
            congestion_mode: CongestionMode::Hotspot,
            long_queue: true,
            datagram_touch: false,
        },
    )
    .await
}

async fn rig_with(first_packets: u32, options: NetworkOptions) -> Rig {
    let phone = Arc::new(Phone::default());
    let params = ServerParams::from_strings("127.0.0.1", 0, SECRET.into(), "127.0.0.1").unwrap();
    let handle = tokio::runtime::Handle::current();
    let server =
        TesmapsServer::start_on_handle_with_options(handle, params, options, phone.clone())
            .unwrap();
    let away = Arc::new(AtomicBool::new(false));
    let address = relay(server.local_addr(), away.clone(), first_packets).await;

    let epoch = tesmaps_cert::current_epoch();
    let hashes = tesmaps_cert::generate_epoch_window(SECRET, epoch, Ipv4Addr::LOCALHOST).unwrap();
    let config = ClientConfig::builder()
        .with_bind_default()
        .with_server_certificate_hashes(hashes.iter().map(|c| Sha256Digest::new(c.sha256_hash)))
        .build();
    let url = format!("https://127.0.0.1:{}/wt", address.port());
    let car = Arc::new(Endpoint::client(config).unwrap().connect(url).await.unwrap());
    let arrived: Arc<Mutex<Vec<(u32, Instant)>>> = Arc::default();
    let (page, frames) = (car.clone(), arrived.clone());
    tokio::spawn(async move {
        let mut stream = page.accept_uni().await.unwrap();
        let mut length = [0u8; 4];
        while stream.read_exact(&mut length).await.is_ok() {
            let mut body = vec![0u8; u32::from_le_bytes(length) as usize];
            stream.read_exact(&mut body).await.unwrap();
            let number = u32::from_le_bytes(body[..4].try_into().unwrap());
            frames.lock().unwrap().push((number, Instant::now()));
        }
    });
    while !phone.connected.load(Ordering::SeqCst) {
        sleep(Duration::from_millis(5)).await;
    }
    Rig {
        phone,
        server,
        away,
        arrived,
        _car: car,
    }
}

impl Rig {
    /// Simulates Android Auto for `length`: 60 fps, or one frame per `patience` while `window`
    /// frames are unacknowledged. Returns the number of refused frames.
    async fn stream(&self, length: Duration, window: i64, patience: Duration, next: &mut u32) -> u32 {
        let start = Instant::now();
        let mut refused = 0;
        while start.elapsed() < length {
            let mut frame = vec![0x5A; 16_000];
            frame[..4].copy_from_slice(&next.to_le_bytes());
            if self.server.send_video(frame, *next == 0) {
                self.phone.unacked.fetch_add(1, Ordering::SeqCst);
                *next += 1;
            } else {
                refused += 1;
            }
            sleep(FRAME).await;
            let full_since = Instant::now();
            while self.phone.unacked.load(Ordering::SeqCst) >= window
                && full_since.elapsed() < patience
            {
                sleep(Duration::from_millis(1)).await;
            }
        }
        refused
    }

    fn assert_all_arrived_in_order(&self, made: u32) {
        let arrived: Vec<u32> = self.arrived.lock().unwrap().iter().map(|(n, _)| *n).collect();
        assert_eq!(arrived, (0..made).collect::<Vec<_>>());
        assert_eq!(self.phone.delivered.load(Ordering::SeqCst), made);
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_long_outage_with_flow_control_refuses_no_frame() {
    let rig = rig().await;
    let mut next = 0;
    assert_eq!(
        rig.stream(Duration::from_millis(500), 8, IMPATIENT, &mut next)
            .await,
        0
    );

    rig.away.store(true, Ordering::SeqCst);
    let refused = rig
        .stream(Duration::from_secs(4), 8, IMPATIENT, &mut next)
        .await;
    rig.away.store(false, Ordering::SeqCst);
    let made_before = next;
    let refused = refused
        + rig
            .stream(Duration::from_millis(500), 8, IMPATIENT, &mut next)
            .await;
    sleep(Duration::from_millis(500)).await;

    assert_eq!(refused, 0);
    assert!(
        made_before < 90,
        "the source did not slow down: {made_before} frames"
    );
    rig.assert_all_arrived_in_order(next);
    rig.server.stop_async().await;
}

/// All frames in flight are lost, and no new one comes that could show that the radio is back.
/// QUIC alone would double its PTO each time (~4.4 s); Hotspot silence probes recover quickly.
#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn the_picture_moves_as_soon_as_the_radio_is_back() {
    let rig = rig().await;
    let mut next = 0;
    rig.stream(Duration::from_millis(500), 8, Duration::MAX, &mut next)
        .await;

    rig.away.store(true, Ordering::SeqCst);
    let (outage, sender) = (
        Duration::from_millis(2500),
        rig.stream(Duration::from_secs(4), 8, Duration::MAX, &mut next),
    );
    let resumed = async {
        sleep(outage).await;
        rig.away.store(false, Ordering::SeqCst);
        let (back, had) = (Instant::now(), rig.arrived.lock().unwrap().len());
        while rig.arrived.lock().unwrap().len() < had + 10 {
            assert!(
                back.elapsed() < Duration::from_secs(1),
                "no picture for 1 s after the radio was back"
            );
            sleep(Duration::from_millis(1)).await;
        }
        back.elapsed()
    };
    let (_, resumed) = tokio::join!(sender, resumed);

    assert!(
        resumed < Duration::from_millis(250),
        "the lost and the new frames took {resumed:?}"
    );
    rig.server.stop_async().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_pause_without_flow_control_loses_and_repeats_no_report() {
    let rig = rig().await;
    let mut next = 0;
    let mut refused = rig
        .stream(Duration::from_millis(300), i64::MAX, IMPATIENT, &mut next)
        .await;

    rig.away.store(true, Ordering::SeqCst);
    refused += rig
        .stream(Duration::from_secs(2), i64::MAX, IMPATIENT, &mut next)
        .await;
    rig.away.store(false, Ordering::SeqCst);
    refused += rig
        .stream(Duration::from_millis(500), i64::MAX, IMPATIENT, &mut next)
        .await;
    sleep(Duration::from_millis(500)).await;

    assert_eq!(refused, 0);
    rig.assert_all_arrived_in_order(next);
    rig.server.stop_async().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn a_connection_that_starts_in_a_radio_pause_is_not_delayed_for_a_second() {
    let start = Instant::now();

    // The phone's first answer: one or two packets carrying its certificate.
    let rig = rig_with(
        2,
        NetworkOptions {
            congestion_mode: CongestionMode::Hotspot,
            long_queue: true,
            datagram_touch: false,
        },
    )
    .await;

    assert!(
        start.elapsed() < Duration::from_millis(600),
        "connected after {:?}",
        start.elapsed()
    );
    rig.server.stop_async().await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn flow_control_delivery_reports_work_on_cubic_and_bbr_too() {
    for mode in [CongestionMode::Cubic, CongestionMode::Bbr] {
        let rig = rig_with(
            0,
            NetworkOptions {
                congestion_mode: mode,
                long_queue: false,
                datagram_touch: false,
            },
        )
        .await;
        let mut next = 0;
        let refused = rig
            .stream(Duration::from_millis(300), 8, IMPATIENT, &mut next)
            .await;
        sleep(Duration::from_millis(200)).await;

        assert_eq!(refused, 0, "mode {mode:?} refused frames");
        assert!(next >= 10, "mode {mode:?} sent too few frames: {next}");
        rig.assert_all_arrived_in_order(next);
        rig.server.stop_async().await;
    }
}
