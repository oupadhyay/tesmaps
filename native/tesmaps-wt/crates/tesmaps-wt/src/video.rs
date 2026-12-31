//! Sends queued video frames over the WebTransport unidirectional stream with zero-copy
//! pooled framing, exact-once delivery reporting, and optional Hotspot in-QUIC pacing + probes.

use crate::delivery::Deliveries;
use crate::link::{LinkState, Probes};
use crate::video_queue::{VideoFrameBytes, VideoQueue, VIDEO_FRAME_PREFIX_LEN};
use bytes::{Bytes, BytesMut};
use std::future::poll_fn;
use std::sync::Arc;
use wtransport::quinn::{SendStream, WriteError};

/// Keeps a zero-length payload's owner (carrying its delivery `Receipt`) alive until QUIC drops
/// the 4-byte length header after peer acknowledgement.
struct HeaderWithOwner {
    header: Bytes,
    _owner: Bytes,
}

impl AsRef<[u8]> for HeaderWithOwner {
    fn as_ref(&self) -> &[u8] {
        &self.header
    }
}

fn attach_owner(header: Bytes, owner: Bytes) -> Bytes {
    Bytes::from_owner(HeaderWithOwner {
        header,
        _owner: owner,
    })
}

/// Ten QUIC packets (~14 KB), which Android can pass to the kernel in a single GSO sendmsg call.
const PIECE: usize = 14_000;

/// Sends queued frames, reports finished (ACKed or evicted) frames via `report`, and invokes
/// `probe` during silence when `link.has_probes()` is true (`CongestionMode::Hotspot`).
pub(crate) async fn send_video(
    stream: &mut SendStream,
    queue: &VideoQueue,
    link: Arc<LinkState>,
    probe: impl Fn(),
    report: impl Fn(u32),
) {
    let deliveries = queue.deliveries();
    let mut probes = Probes::new(Arc::clone(&link));
    let mut header_slab = BytesMut::with_capacity(4096);

    let write = async {
        while let Some(frame) = queue.pop_bytes(&mut header_slab).await {
            if let Err(e) = write_frame(stream, frame, deliveries, &link).await {
                tracing::debug!("video stream write ended: {e}");
                break;
            }
            // Yield cooperatively when Tokio's per-poll budget runs low so tight bursts never
            // starve Control+Audio or datagram tasks.
            tokio::task::consume_budget().await;
        }
        let _ = stream.finish();
    };
    let watch = async {
        loop {
            tokio::select! {
                biased;
                () = deliveries.wait() => deliveries.report(&report),
                // Sharing the outer select ensures pushing a frame wakes this branch immediately.
                () = poll_fn(|cx| probes.poll_due(deliveries.any_open(), cx)), if link.has_probes() => probe(),
            }
        }
    };
    tokio::select! {
        () = write => {}
        () = watch => {}
    }
}

/// Writes `[len: u32 LE][payload]` with zero payload copy.
///
/// - When `link.is_bounded()` is false (`Cubic` / `Bbr`), hands the entire frame to QUIC in one
///   call while tracking `deliveries.in_quic()`.
/// - When `link.is_bounded()` is true (`Hotspot`), paces 14 KB pieces against `link.video_limit()`
///   (64-128 KiB) so control pings, touches, and probes never queue behind a large keyframe.
async fn write_frame(
    stream: &mut SendStream,
    frame: VideoFrameBytes,
    deliveries: &Arc<Deliveries>,
    link: &LinkState,
) -> Result<(), WriteError> {
    if !link.is_bounded() {
        return match frame {
            VideoFrameBytes::Single(chunk) => {
                let handed = deliveries.hand_over(chunk);
                stream.write_chunk(handed).await
            }
            VideoFrameBytes::HeaderAndBody(header, body) => {
                if body.is_empty() {
                    let handed = deliveries.hand_over(attach_owner(header, body));
                    stream.write_chunk(handed).await
                } else {
                    let mut chunks = [header, deliveries.hand_over(body)];
                    stream.write_all_chunks(&mut chunks).await
                }
            }
        };
    }

    let (header, mut body) = match frame {
        VideoFrameBytes::Single(mut framed) => {
            debug_assert!(framed.len() >= VIDEO_FRAME_PREFIX_LEN);
            let header = framed.split_to(VIDEO_FRAME_PREFIX_LEN);
            (header, framed)
        }
        VideoFrameBytes::HeaderAndBody(header, body) => {
            if body.is_empty() {
                (
                    deliveries.hand_over(attach_owner(header, body)),
                    Bytes::new(),
                )
            } else {
                (header, body)
            }
        }
    };

    let mut chunks = Vec::with_capacity(1 + body.len().div_ceil(PIECE));
    chunks.push(header);
    while !body.is_empty() {
        let piece = body.len().min(PIECE);
        if deliveries.in_quic() + piece as u64 <= link.video_limit() {
            chunks.push(deliveries.hand_over(body.split_to(piece)));
        } else if chunks.is_empty() {
            deliveries.less_in_quic().await;
        } else {
            stream.write_all_chunks(&mut chunks).await?;
            chunks.clear();
        }
    }
    if !chunks.is_empty() {
        stream.write_all_chunks(&mut chunks).await?;
    }
    Ok(())
}

/// Real QUIC endpoints over an in-memory radio on Tokio's virtual clock for deterministic testing.
#[cfg(test)]
mod tests {
    use super::*;
    use crate::link::PROBE;
    use crate::server::{build_transport_config, CongestionMode};
    use crate::video_queue::LONG_VIDEO_QUEUE_CAPACITY;
    use std::collections::VecDeque;
    use std::io::{self, IoSliceMut};
    use std::net::SocketAddr;
    use std::pin::Pin;
    use std::sync::Mutex;
    use std::task::{Context, Poll, Waker};
    use std::time::Duration;
    use tokio::time::{sleep, sleep_until, Instant};
    use wtransport::quinn::udp::{RecvMeta, Transmit};
    use wtransport::quinn::{
        AsyncUdpSocket, Connection, Endpoint, EndpointConfig, TokioRuntime, UdpPoller,
    };

    const MS: Duration = Duration::from_millis(1);

    #[derive(Debug, Clone)]
    struct Radio {
        bytes_per_ms: f64,
        /// Share of packets dropped in both directions.
        loss: f64,
        /// All packets dropped between these instants.
        away: Option<(Instant, Instant)>,
    }

    #[derive(Debug)]
    struct Air {
        radio: Mutex<Radio>,
        random: Mutex<u64>,
    }

    impl Air {
        fn loses(&self, now: Instant) -> bool {
            let radio = self.radio.lock().unwrap();
            if radio.away.is_some_and(|(from, to)| from <= now && now < to) {
                return true;
            }
            let mut state = self.random.lock().unwrap();
            *state = state.wrapping_add(0x9E37_79B9_7F4A_7C15);
            let mut z = *state;
            z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
            z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
            ((z ^ (z >> 31)) >> 11) as f64 / (1u64 << 53) as f64 <= radio.loss && radio.loss > 0.0
        }
    }

    #[derive(Debug, Default)]
    struct Inbox {
        packets: VecDeque<(Instant, Vec<u8>)>,
        waker: Option<Waker>,
        free_at: Option<Instant>,
        calls: (u64, u64),
    }

    #[derive(Debug)]
    struct Socket {
        address: SocketAddr,
        peer: SocketAddr,
        inbox: Arc<Mutex<Inbox>>,
        outbox: Arc<Mutex<Inbox>>,
        air: Arc<Air>,
    }

    #[derive(Debug)]
    struct AlwaysWritable;

    impl UdpPoller for AlwaysWritable {
        fn poll_writable(self: Pin<&mut Self>, _cx: &mut Context) -> Poll<io::Result<()>> {
            Poll::Ready(Ok(()))
        }
    }

    impl AsyncUdpSocket for Socket {
        fn create_io_poller(self: Arc<Self>) -> Pin<Box<dyn UdpPoller>> {
            Box::pin(AlwaysWritable)
        }

        fn try_send(&self, transmit: &Transmit) -> io::Result<()> {
            let now = Instant::now();
            let bytes_per_ms = self.air.radio.lock().unwrap().bytes_per_ms;
            let mut outbox = self.outbox.lock().unwrap();
            outbox.calls.0 += 1;
            for packet in transmit
                .contents
                .chunks(transmit.segment_size.unwrap_or(transmit.contents.len()))
            {
                outbox.calls.1 += 1;
                let sent = outbox.free_at.unwrap_or(now).max(now)
                    + MS.mul_f64(packet.len() as f64 / bytes_per_ms);
                outbox.free_at = Some(sent);
                if !self.air.loses(sent) {
                    outbox.packets.push_back((sent + 2 * MS, packet.to_vec()));
                }
            }
            if let Some(waker) = outbox.waker.take() {
                waker.wake();
            }
            Ok(())
        }

        fn poll_recv(
            &self,
            cx: &mut Context,
            bufs: &mut [IoSliceMut<'_>],
            meta: &mut [RecvMeta],
        ) -> Poll<io::Result<usize>> {
            let mut inbox = self.inbox.lock().unwrap();
            match inbox.packets.front() {
                Some((at, _)) if *at <= Instant::now() => {
                    let (_, packet) = inbox.packets.pop_front().unwrap();
                    bufs[0][..packet.len()].copy_from_slice(&packet);
                    meta[0] = RecvMeta {
                        addr: self.peer,
                        len: packet.len(),
                        stride: packet.len(),
                        ecn: None,
                        dst_ip: None,
                    };
                    Poll::Ready(Ok(1))
                }
                Some((at, _)) => {
                    let (at, waker) = (*at, cx.waker().clone());
                    tokio::spawn(async move {
                        sleep_until(at).await;
                        waker.wake();
                    });
                    Poll::Pending
                }
                None => {
                    inbox.waker = Some(cx.waker().clone());
                    Poll::Pending
                }
            }
        }

        fn local_addr(&self) -> io::Result<SocketAddr> {
            Ok(self.address)
        }

        fn max_transmit_segments(&self) -> usize {
            64
        }

        fn may_fragment(&self) -> bool {
            false
        }
    }

    struct Rig {
        air: Arc<Air>,
        to_car: Arc<Mutex<Inbox>>,
        phone: Connection,
        car: Connection,
        _ends: (Endpoint, Endpoint),
        queue: Arc<VideoQueue>,
        arrived: Arc<Mutex<Vec<(u32, Instant)>>>,
        reported: Arc<Mutex<u32>>,
    }

    async fn rig(bytes_per_ms: f64, seed: u64) -> Rig {
        rig_with(bytes_per_ms, seed, CongestionMode::Hotspot).await
    }

    async fn rig_with(bytes_per_ms: f64, seed: u64, mode: CongestionMode) -> Rig {
        let air = Arc::new(Air {
            radio: Mutex::new(Radio {
                bytes_per_ms,
                loss: 0.0,
                away: None,
            }),
            random: Mutex::new(seed),
        });
        let (to_phone, to_car) = (
            Arc::<Mutex<Inbox>>::default(),
            Arc::<Mutex<Inbox>>::default(),
        );
        let phone_at: SocketAddr = "127.0.0.1:1".parse().unwrap();
        let car_at: SocketAddr = "127.0.0.1:2".parse().unwrap();
        let end = |address, peer, inbox: &Arc<Mutex<Inbox>>, outbox: &Arc<Mutex<Inbox>>, server| {
            let socket = Socket {
                address,
                peer,
                inbox: inbox.clone(),
                outbox: outbox.clone(),
                air: air.clone(),
            };
            Endpoint::new_with_abstract_socket(
                EndpointConfig::default(),
                server,
                Arc::new(socket),
                Arc::new(TokioRuntime),
            )
            .unwrap()
        };
        let (phone_config, car_config) =
            crate::server::test_configs(phone_at, build_transport_config(mode));
        let phone_end = end(phone_at, car_at, &to_phone, &to_car, Some(phone_config));
        let car_end = end(car_at, phone_at, &to_car, &to_phone, None);
        let connecting = car_end.connect_with(car_config, phone_at, "localhost").unwrap();
        let (phone, car) = tokio::join!(
            async { phone_end.accept().await.unwrap().await.unwrap() },
            async { connecting.await.unwrap() }
        );

        let queue = Arc::new(VideoQueue::new(LONG_VIDEO_QUEUE_CAPACITY));
        let (sender, frames) = (phone.clone(), queue.clone());
        let reported: Arc<Mutex<u32>> = Arc::default();
        let count = reported.clone();
        tokio::spawn(async move {
            let mut stream = sender.open_uni().await.unwrap();
            let link = LinkState::of(&sender);
            let probe = || drop(sender.send_datagram(Bytes::from_static(&PROBE)));
            send_video(&mut stream, &frames, link, probe, |n| {
                *count.lock().unwrap() += n
            })
            .await;
        });
        let arrived: Arc<Mutex<Vec<(u32, Instant)>>> = Arc::default();
        let (page, seen) = (car.clone(), arrived.clone());
        tokio::spawn(async move {
            let mut stream = page.accept_uni().await.unwrap();
            let mut length = [0u8; 4];
            while stream.read_exact(&mut length).await.is_ok() {
                let mut body = vec![0u8; u32::from_le_bytes(length) as usize];
                stream.read_exact(&mut body).await.unwrap();
                if body.len() >= 4 {
                    seen.lock()
                        .unwrap()
                        .push((u32::from_le_bytes(body[..4].try_into().unwrap()), Instant::now()));
                }
            }
        });
        Rig {
            air,
            to_car,
            phone,
            car,
            _ends: (phone_end, car_end),
            queue,
            arrived,
            reported,
        }
    }

    impl Rig {
        async fn stream(&self, first: u32, count: u32, bytes: impl Fn(u32) -> usize) {
            for number in first..first + count {
                let mut frame = vec![0; bytes(number)];
                frame[..4].copy_from_slice(&number.to_le_bytes());
                assert!(self.queue.push(frame, number == 0));
                sleep(Duration::from_micros(16_667)).await;
            }
        }
    }

    async fn resume_after_pause(loss: f64, seed: u64) -> (Duration, Duration) {
        let rig = rig(5000.0, seed).await;
        rig.air.radio.lock().unwrap().loss = loss;
        rig.stream(0, 240, |_| 16_000).await;
        sleep(Duration::from_secs(2)).await;
        assert_eq!(rig.arrived.lock().unwrap().len(), 240);

        let back = Instant::now() + 2500 * MS;
        rig.air.radio.lock().unwrap().away = Some((Instant::now(), back));
        rig.stream(240, 8, |_| 16_000).await;
        sleep_until(back + Duration::from_secs(20)).await;

        let arrived = rig.arrived.lock().unwrap().clone();
        assert_eq!(
            arrived.iter().map(|(n, _)| *n).collect::<Vec<_>>(),
            (0..248).collect::<Vec<_>>()
        );
        assert_eq!(*rig.reported.lock().unwrap(), 248);
        (arrived[240].1 - back, arrived[247].1 - back)
    }

    #[tokio::test(start_paused = true)]
    async fn the_picture_is_back_soon_after_a_pause_also_on_a_link_that_loses_packets() {
        for (loss, limit) in [(0.0, 100), (0.05, 500), (0.15, 700)] {
            let mut times = Vec::new();
            for seed in 1..=20 {
                times.push(resume_after_pause(loss, seed).await);
            }
            times.sort_unstable();
            assert!(times[19].0 < limit * MS, "loss {loss}: {:?}", times[19]);
        }
    }

    #[tokio::test(start_paused = true)]
    async fn only_hotspot_mode_caps_in_quic_video_and_emits_silence_probes() {
        for mode in [
            CongestionMode::Hotspot,
            CongestionMode::Cubic,
            CongestionMode::Bbr,
        ] {
            let is_hotspot = mode == CongestionMode::Hotspot;
            let rig = rig_with(1000.0, 1, mode).await;
            assert!(rig.queue.push(vec![0; 1_000_000], true));
            sleep(5 * MS).await;
            let held = rig.queue.deliveries().in_quic();
            assert_eq!(
                held > 128 * 1024,
                !is_hotspot,
                "mode {mode:?}: QUIC has {held} bytes"
            );

            sleep(Duration::from_secs(5)).await;
            assert_eq!(
                *rig.reported.lock().unwrap(),
                1,
                "mode {mode:?}: each frame is reported exactly once"
            );

            rig.air.radio.lock().unwrap().away =
                Some((Instant::now(), Instant::now() + Duration::from_secs(5)));
            assert!(rig.queue.push(vec![0; 1000], false));
            let before = rig.to_car.lock().unwrap().calls.1;
            sleep(Duration::from_secs(2)).await;
            let sent = rig.to_car.lock().unwrap().calls.1 - before;
            assert_eq!(
                sent > 15,
                is_hotspot,
                "mode {mode:?}: {sent} packets into the silence"
            );
        }
    }

    #[tokio::test(start_paused = true)]
    async fn pooled_prefixed_frames_work_with_hotspot_pacing_and_recycle_on_ack() {
        let rig = rig_with(1000.0, 1, CongestionMode::Hotspot).await;
        // 160 KiB pooled buffer (within 256 KiB pool retain cap, larger than 128 KiB Hotspot limit).
        let payload_len = 160 * 1024;
        let mut buf = rig.queue.checkout_prefixed(payload_len);
        buf.payload_mut()[..4].copy_from_slice(&42u32.to_le_bytes());
        assert!(rig.queue.push_prefixed(buf, true));

        // While the frame is still being paced/in-flight, it is neither recycled nor reported.
        sleep(5 * MS).await;
        assert!(rig.queue.deliveries().in_quic() <= 128 * 1024);
        assert_eq!(rig.queue.pooled_buffer_count(), 0);
        assert_eq!(*rig.reported.lock().unwrap(), 0);

        // Once the car receives and ACKs the entire frame, buffer recycles and delivery reports once.
        sleep(Duration::from_secs(2)).await;
        assert_eq!(rig.arrived.lock().unwrap().len(), 1);
        assert_eq!(rig.arrived.lock().unwrap()[0].0, 42);
        assert_eq!(*rig.reported.lock().unwrap(), 1);
        assert_eq!(rig.queue.pooled_buffer_count(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn a_ping_does_not_wait_for_a_large_frame() {
        let rig = rig(1000.0, 1).await;
        let (mut ask, mut answer) = rig.car.open_bi().await.unwrap();
        ask.write_all(b"ping").await.unwrap();
        let (mut control, mut asked) = rig.phone.accept_bi().await.unwrap();
        control.set_priority(10).unwrap();
        asked.read_exact(&mut [0; 4]).await.unwrap();
        assert!(rig.queue.push(vec![0; 2_000_000], true));
        sleep(100 * MS).await;

        let start = Instant::now();
        control.write_all(b"pong").await.unwrap();
        answer.read_exact(&mut [0; 4]).await.unwrap();

        // At most the 128 kB already in QUIC.
        assert!(start.elapsed() < 200 * MS, "{:?}", start.elapsed());
    }

    #[tokio::test(start_paused = true)]
    async fn a_frame_leaves_in_as_few_send_calls_as_possible() {
        let rig = rig(5000.0, 1).await;
        let size = |number: u32| 2_000 + (number * 7919 % 53) as usize * 538;
        rig.stream(0, 60, size).await;
        let before = rig.to_car.lock().unwrap().calls;
        rig.stream(60, 600, size).await;
        let after = rig.to_car.lock().unwrap().calls;

        let calls = after.0 - before.0;
        let least: u64 = (60..660)
            .map(|n| (size(n) + 4).div_ceil(1415).div_ceil(10) as u64)
            .sum();
        assert!(
            calls <= least * 11 / 10,
            "{calls} calls, {least} would do"
        );
    }

    #[tokio::test(start_paused = true)]
    async fn empty_raw_frame_tracks_receipt_until_quic_acknowledges_header() {
        for mode in [CongestionMode::Cubic, CongestionMode::Hotspot] {
            let rig = rig_with(1000.0, 1, mode).await;
            // Pause the radio before pushing an empty raw frame so QUIC cannot receive an ACK yet.
            let back = Instant::now() + Duration::from_secs(1);
            rig.air.radio.lock().unwrap().away = Some((Instant::now(), back));

            assert!(rig.queue.push(Vec::new(), true));
            sleep(50 * MS).await;

            // Header is buffered in QUIC awaiting ACK: receipt must NOT have fired yet.
            assert_eq!(
                *rig.reported.lock().unwrap(),
                0,
                "mode {mode:?}: empty frame reported before ACK"
            );
            assert!(
                rig.queue.deliveries().in_quic() >= 4,
                "mode {mode:?}: empty frame 4B header not tracked in_quic"
            );

            // Once radio returns and car ACKs the 4-byte length header, delivery reports once.
            sleep_until(back + Duration::from_secs(3)).await;
            assert_eq!(
                *rig.reported.lock().unwrap(),
                1,
                "mode {mode:?}: empty frame must report once after ACK"
            );
            assert_eq!(rig.queue.deliveries().in_quic(), 0);
        }
    }
}
