use std::net::{IpAddr, Ipv4Addr};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tesmaps_wt::server::{ServerCallbacks, ServerParams, TesmapsServer};
use tesmaps_wt::video_queue::{VideoQueue, VIDEO_QUEUE_CAPACITY};
use tesmaps_wt::wire::{
    read_control_frame, write_control_frame, MSG_TYPE_CONTROL_JSON, MSG_TYPE_TOUCH_BINARY,
};
use wtransport::tls::Sha256Digest;
use wtransport::ClientConfig;

struct BenchCallbacks {
    touches: AtomicUsize,
    touch_rx_times: Mutex<Vec<Instant>>,
    server: Mutex<Option<Arc<TesmapsServer>>>,
}

impl BenchCallbacks {
    fn new() -> Self {
        Self {
            touches: AtomicUsize::new(0),
            touch_rx_times: Mutex::new(Vec::with_capacity(512)),
            server: Mutex::new(None),
        }
    }
}

impl ServerCallbacks for BenchCallbacks {
    fn on_client_connected(&self, _remote_addr: &str) {}
    fn on_client_disconnected(&self, _reason: &str) {}
    fn on_control_message(&self, json_utf8: &[u8]) {
        // Echo ping back immediately as pong
        if let Some(srv) = self.server.lock().unwrap().as_ref() {
            let _ = srv.send_control(json_utf8.to_vec());
        }
    }
    fn on_touch_event(&self, _touch_bytes: &[u8]) {
        self.touches.fetch_add(1, Ordering::Relaxed);
        self.touch_rx_times.lock().unwrap().push(Instant::now());
    }
    fn on_server_error(&self, message: &str) {
        eprintln!("server error: {message}");
    }
}

fn percentile_us(sorted: &[u128], pct: usize) -> f64 {
    if sorted.is_empty() {
        return 0.0;
    }
    let idx = ((sorted.len() * pct) / 100).min(sorted.len() - 1);
    sorted[idx] as f64
}

#[tokio::test]
async fn bench_rust_quic_e2e_and_queue() {
    if std::env::var("TESMAPS_BENCH").as_deref() != Ok("1") {
        return;
    }

    // 1. VideoQueue microbenchmark (bounded in-flight <= 32 so zero drops)
    let q = Arc::new(VideoQueue::new(VIDEO_QUEUE_CAPACITY));
    let q_frames = 5_000usize;
    let payload = vec![0xABu8; 64 * 1024];
    let q_in_flight = Arc::new(AtomicUsize::new(0));
    let q_in_flight_c = Arc::clone(&q_in_flight);
    let q_consumer = Arc::clone(&q);
    let consumer = tokio::spawn(async move {
        let mut count = 0usize;
        while let Some(_pkt) = q_consumer.pop().await {
            q_in_flight_c.fetch_sub(1, Ordering::Relaxed);
            count += 1;
            if count == q_frames {
                break;
            }
        }
        count
    });
    let qt0 = Instant::now();
    for i in 0..q_frames {
        while q_in_flight.load(Ordering::Relaxed) >= 32 {
            tokio::task::yield_now().await;
        }
        assert!(q.push(payload.clone(), i % 60 == 0));
        q_in_flight.fetch_add(1, Ordering::Relaxed);
    }
    let popped = consumer.await.unwrap();
    assert_eq!(popped, q_frames);
    let q_elapsed = qt0.elapsed();
    let q_ns_per_frame = q_elapsed.as_nanos() as f64 / q_frames as f64;

    // 2. Full loopback QUIC WebTransport E2E benchmark (video stream + interleaved pings + touches)
    let cb = Arc::new(BenchCallbacks::new());
    let params = ServerParams {
        bind_ip: IpAddr::V4(Ipv4Addr::LOCALHOST),
        port: 0,
        secret: "TESMAPS1".to_string(),
        virtual_ip: Ipv4Addr::LOCALHOST,
        epoch_provider: None,
        rollover_check_interval: Duration::from_secs(30),
    };
    let server = Arc::new(
        TesmapsServer::start_on_handle(tokio::runtime::Handle::current(), params, cb.clone())
            .expect("start server"),
    );
    *cb.server.lock().unwrap() = Some(Arc::clone(&server));
    let port = server.local_addr().port();

    let ep0 = server.active_epoch();
    let certs = tesmaps_cert::generate_epoch_window("TESMAPS1", ep0, Ipv4Addr::LOCALHOST).unwrap();
    let hashes: Vec<Sha256Digest> = certs.iter().map(|c| Sha256Digest::new(c.sha256_hash)).collect();
    let client_cfg = ClientConfig::builder()
        .with_bind_default()
        .with_server_certificate_hashes(hashes)
        .build();
    let endpoint = wtransport::Endpoint::client(client_cfg).unwrap();
    let conn = endpoint
        .connect(format!("https://127.0.0.1:{port}/wt"))
        .await
        .unwrap();

    let (mut ctrl_send, mut ctrl_recv) = conn.open_bi().await.unwrap().await.unwrap();
    let mut video_recv = conn.accept_uni().await.unwrap();

    let warmup = 100usize;
    let measured = 600usize;
    let frame_size = 64 * 1024usize;
    let total = warmup + measured;

    // Video receiver task
    let quic_in_flight = Arc::new(AtomicUsize::new(0));
    let quic_in_flight_rx = Arc::clone(&quic_in_flight);
    let rx_task = tokio::spawn(async move {
        let mut len_buf = [0u8; 4];
        let mut buf = vec![0u8; frame_size + 64];
        let mut start = None;
        let mut total_bytes = 0usize;
        for i in 0..total {
            video_recv.read_exact(&mut len_buf).await.unwrap();
            let len = u32::from_le_bytes(len_buf) as usize;
            if buf.len() < len {
                buf.resize(len, 0);
            }
            video_recv.read_exact(&mut buf[..len]).await.unwrap();
            quic_in_flight_rx.fetch_sub(1, Ordering::Relaxed);
            if i == warmup {
                start = Some(Instant::now());
            } else if i > warmup {
                total_bytes += len;
            }
        }
        (start.unwrap().elapsed(), total_bytes)
    });

    // Interleaved ping + touch latency under full video load
    let ping_count = 60usize;
    let touch_count = 60usize;
    let mut touch_tx_times = Vec::with_capacity(touch_count);
    let mut ping_rtts_us = Vec::with_capacity(ping_count);

    let touch_pkt = [0x10u8, 0x02, 0x00, 0x01, 0, 0, 0, 128, 0, 64, 0, 0];
    let ping_payload = br#"{"type":"ping","seq":1,"clientTsMs":123456}"#;

    // Producer task blasting realistic 64KB frames (bounded in-flight <= 32 so zero drops)
    let srv_prod = Arc::clone(&server);
    let quic_in_flight_tx = Arc::clone(&quic_in_flight);
    let prod_task = tokio::spawn(async move {
        let mut frame = vec![0x5Au8; frame_size];
        frame[0] = 0x01;
        for i in 0..total {
            while quic_in_flight_tx.load(Ordering::Relaxed) >= 32 {
                tokio::task::yield_now().await;
            }
            assert!(srv_prod.send_video(frame.clone(), i % 60 == 0));
            quic_in_flight_tx.fetch_add(1, Ordering::Relaxed);
        }
    });

    for _ in 0..ping_count {
        let t0 = Instant::now();
        write_control_frame(&mut ctrl_send, MSG_TYPE_CONTROL_JSON, ping_payload)
            .await
            .unwrap();
        let reply = read_control_frame(&mut ctrl_recv).await.unwrap();
        assert!(reply.is_some());
        ping_rtts_us.push(t0.elapsed().as_micros());

        touch_tx_times.push(Instant::now());
        write_control_frame(&mut ctrl_send, MSG_TYPE_TOUCH_BINARY, &touch_pkt)
            .await
            .unwrap();
    }

    prod_task.await.unwrap();
    let (vid_elapsed, total_bytes) = rx_task.await.unwrap();

    // Wait briefly for last touches
    for _ in 0..50 {
        if cb.touches.load(Ordering::Relaxed) >= touch_count {
            break;
        }
        tokio::time::sleep(Duration::from_millis(2)).await;
    }

    let rx_times = cb.touch_rx_times.lock().unwrap().clone();
    let mut touch_us: Vec<u128> = touch_tx_times
        .iter()
        .zip(rx_times.iter())
        .map(|(tx, rx)| rx.saturating_duration_since(*tx).as_micros())
        .collect();
    touch_us.sort_unstable();
    ping_rtts_us.sort_unstable();

    let mbps = (total_bytes as f64 * 8.0) / (vid_elapsed.as_secs_f64() * 1_000_000.0);
    let us_per_frame = vid_elapsed.as_micros() as f64 / measured as f64;

    println!(
        r#"BENCH_JSON:{{"suite":"rust_quic_e2e","frames":{},"throughput_mbps":{:.1},"us_per_frame":{:.1},"queue_ns_per_frame":{:.1},"ping_rtt_p50_us":{:.1},"ping_rtt_p95_us":{:.1},"touch_e2e_p50_us":{:.1},"touch_e2e_p95_us":{:.1},"dropped":{}}}"#,
        measured,
        mbps,
        us_per_frame,
        q_ns_per_frame,
        percentile_us(&ping_rtts_us, 50),
        percentile_us(&ping_rtts_us, 95),
        percentile_us(&touch_us, 50),
        percentile_us(&touch_us, 95),
        server.dropped_video_frames(),
    );

    server.stop_async().await;
}
