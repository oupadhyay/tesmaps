//! Sends the video queue over one QUIC stream.
//!
//! The video limits itself: only [`LinkState::video_limit`] bytes of it are with QUIC at a time. All streams of a
//! connection share QUIC's own limits, so if the video used those, a ping would have to wait for a large frame.

use crate::delivery::Deliveries;
use crate::link::{LinkState, Probes};
use crate::video_queue::VideoQueue;
use bytes::Bytes;
use std::future::poll_fn;
use std::sync::Arc;
use wtransport::quinn::{SendStream, WriteError};

/// Ten packets, which Android can pass to the kernel in one call.
const PIECE: usize = 14_000;

/// Sends the queued frames, passes those that the car has to `report`, and calls `probe` while it owes us a sign of
/// life. The answer to any packet makes QUIC send what the radio lost.
pub(crate) async fn send_video(
    stream: &mut SendStream,
    queue: &VideoQueue,
    link: Arc<LinkState>,
    probe: impl Fn(),
    report: impl Fn(u32),
) {
    let deliveries = queue.deliveries();
    let mut probes = Probes::new(Arc::clone(&link));
    let write = async {
        while let Some(packet) = queue.pop().await {
            if let Err(e) = write_frame(stream, packet.data, deliveries, &link).await {
                tracing::debug!("video stream write ended: {e}");
                break;
            }
        }
        let _ = stream.finish();
    };
    let watch = async {
        loop {
            tokio::select! {
                biased;
                () = deliveries.wait() => deliveries.report(&report),
                // Every frame wakes this task, so the first wait starts with the frame.
                () = poll_fn(|cx| probes.poll_due(deliveries.any_open(), cx)), if link.has_probes() => probe(),
            }
        }
    };
    tokio::select! {
        () = write => {}
        () = watch => {}
    }
}

/// Writes `[len: u32 LE][frame]` without a copy, and as much of it at once as the limit allows, so that it leaves in few
/// and full packets.
async fn write_frame(
    stream: &mut SendStream,
    mut frame: Bytes,
    deliveries: &Arc<Deliveries>,
    link: &LinkState,
) -> Result<(), WriteError> {
    let length = u32::try_from(frame.len()).unwrap_or(u32::MAX);
    let mut chunks = vec![Bytes::copy_from_slice(&length.to_le_bytes())];
    while !frame.is_empty() {
        let piece = frame.len().min(PIECE);
        if deliveries.in_quic() + piece as u64 <= link.video_limit() {
            chunks.push(deliveries.hand_over(frame.split_to(piece)));
        } else if chunks.is_empty() {
            deliveries.less_in_quic().await;
        } else {
            stream.write_all_chunks(&mut chunks).await?;
            chunks.clear();
        }
    }
    stream.write_all_chunks(&mut chunks).await
}

/// The real QUIC of both sides over a radio that exists only in memory, on tokio's virtual clock. So the load of the
/// machine changes nothing.
#[cfg(test)]
mod tests {
    use super::*;
    use crate::link::{transport_config, PROBE};
    use std::collections::VecDeque;
    use std::io::{self, IoSliceMut};
    use std::net::SocketAddr;
    use std::pin::Pin;
    use std::sync::Mutex;
    use std::task::{Context, Poll, Waker};
    use std::time::Duration;
    use tokio::time::{sleep, sleep_until, Instant};
    use wtransport::quinn::udp::{RecvMeta, Transmit};
    use wtransport::quinn::{AsyncUdpSocket, Connection, Endpoint, EndpointConfig, TokioRuntime, UdpPoller};

    const MS: Duration = Duration::from_millis(1);

    #[derive(Debug, Clone)]
    struct Radio {
        bytes_per_ms: f64,
        /// Share of the packets that get lost, in both directions.
        loss: f64,
        /// All packets get lost between these two.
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
            // SplitMix64, as in the bench.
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
        /// The radio is busy until then with what it has.
        free_at: Option<Instant>,
        /// Send calls that brought these packets, and the packets.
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
            for packet in transmit.contents.chunks(transmit.segment_size.unwrap_or(transmit.contents.len())) {
                outbox.calls.1 += 1;
                let sent = outbox.free_at.unwrap_or(now).max(now) + MS.mul_f64(packet.len() as f64 / bytes_per_ms);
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

        fn poll_recv(&self, cx: &mut Context, bufs: &mut [IoSliceMut<'_>], meta: &mut [RecvMeta]) -> Poll<io::Result<usize>> {
            let mut inbox = self.inbox.lock().unwrap();
            match inbox.packets.front() {
                Some((at, _)) if *at <= Instant::now() => {
                    let (_, packet) = inbox.packets.pop_front().unwrap();
                    bufs[0][..packet.len()].copy_from_slice(&packet);
                    meta[0] = RecvMeta { addr: self.peer, len: packet.len(), stride: packet.len(), ecn: None, dst_ip: None };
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

        /// As on Android.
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
        /// Complete frames in the car, as (number, arrival).
        arrived: Arc<Mutex<Vec<(u32, Instant)>>>,
        reported: Arc<Mutex<u32>>,
    }

    async fn rig(bytes_per_ms: f64, seed: u64) -> Rig {
        rig_with(bytes_per_ms, seed, true).await
    }

    async fn rig_with(bytes_per_ms: f64, seed: u64, tuned: bool) -> Rig {
        let air = Arc::new(Air {
            radio: Mutex::new(Radio { bytes_per_ms, loss: 0.0, away: None }),
            random: Mutex::new(seed),
        });
        let (to_phone, to_car) = (Arc::<Mutex<Inbox>>::default(), Arc::<Mutex<Inbox>>::default());
        let phone_at: SocketAddr = "127.0.0.1:1".parse().unwrap();
        let car_at: SocketAddr = "127.0.0.1:2".parse().unwrap();
        let end = |address, peer, inbox: &Arc<Mutex<Inbox>>, outbox: &Arc<Mutex<Inbox>>, server| {
            let socket = Socket { address, peer, inbox: inbox.clone(), outbox: outbox.clone(), air: air.clone() };
            Endpoint::new_with_abstract_socket(EndpointConfig::default(), server, Arc::new(socket), Arc::new(TokioRuntime)).unwrap()
        };
        let (phone_config, car_config) = crate::server::test_configs(phone_at, transport_config(tuned));
        let phone_end = end(phone_at, car_at, &to_phone, &to_car, Some(phone_config));
        let car_end = end(car_at, phone_at, &to_car, &to_phone, None);
        let connecting = car_end.connect_with(car_config, phone_at, "localhost").unwrap();
        let (phone, car) = tokio::join!(async { phone_end.accept().await.unwrap().await.unwrap() }, async { connecting.await.unwrap() });

        let queue = Arc::new(VideoQueue::new(crate::video_queue::VIDEO_QUEUE_CAPACITY));
        let (sender, frames) = (phone.clone(), queue.clone());
        let reported: Arc<Mutex<u32>> = Arc::default();
        let count = reported.clone();
        tokio::spawn(async move {
            let mut stream = sender.open_uni().await.unwrap();
            let link = LinkState::of(&sender);
            let probe = || drop(sender.send_datagram(Bytes::from_static(&PROBE)));
            send_video(&mut stream, &frames, link, probe, |n| *count.lock().unwrap() += n).await;
        });
        let arrived: Arc<Mutex<Vec<(u32, Instant)>>> = Arc::default();
        let (page, seen) = (car.clone(), arrived.clone());
        tokio::spawn(async move {
            let mut stream = page.accept_uni().await.unwrap();
            let mut length = [0u8; 4];
            while stream.read_exact(&mut length).await.is_ok() {
                let mut body = vec![0u8; u32::from_le_bytes(length) as usize];
                stream.read_exact(&mut body).await.unwrap();
                seen.lock().unwrap().push((u32::from_le_bytes(body[..4].try_into().unwrap()), Instant::now()));
            }
        });
        Rig { air, to_car, phone, car, _ends: (phone_end, car_end), queue, arrived, reported }
    }

    impl Rig {
        /// Sends `count` frames, one each 1/60 s.
        async fn stream(&self, first: u32, count: u32, bytes: impl Fn(u32) -> usize) {
            for number in first..first + count {
                let mut frame = vec![0; bytes(number)];
                frame[..4].copy_from_slice(&number.to_le_bytes());
                assert!(self.queue.push(frame, number == 0));
                sleep(Duration::from_micros(16_667)).await;
            }
        }
    }

    /// 8 frames in flight are lost in a pause of 2.5 s. How long after it does the car have the next, and all of them?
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
        assert_eq!(arrived.iter().map(|(n, _)| *n).collect::<Vec<_>>(), (0..248).collect::<Vec<_>>());
        assert_eq!(*rig.reported.lock().unwrap(), 248);
        (arrived[240].1 - back, arrived[247].1 - back)
    }

    /// quinn's defaults need about 2 s, with or without losses.
    #[tokio::test(start_paused = true)]
    async fn the_picture_is_back_soon_after_a_pause_also_on_a_link_that_loses_packets() {
        for (loss, limit) in [(0.0, 100), (0.05, 500), (0.15, 700)] {
            let mut times = Vec::new();
            for seed in 1..=20 {
                times.push(resume_after_pause(loss, seed).await);
            }
            times.sort_unstable();
            println!("loss {loss}: first frame, all frames: median {:?}, worst {:?}", times[10], times[19]);
            assert!(times[19].0 < limit * MS, "loss {loss}: {:?}", times[19]);
        }
    }

    /// The switch must really bring the old behaviour back, or a comparison in the car would compare nothing.
    #[tokio::test(start_paused = true)]
    async fn without_the_tuned_link_all_video_goes_to_quic_at_once_and_no_probe_follows() {
        for tuned in [true, false] {
            let rig = rig_with(1000.0, 1, tuned).await;
            assert!(rig.queue.push(vec![0; 1_000_000], true));
            sleep(5 * MS).await;
            let held = rig.queue.deliveries().in_quic();
            assert_eq!(held > 128 * 1024, !tuned, "tuned {tuned}: QUIC has {held} bytes");

            sleep(Duration::from_secs(5)).await;
            assert_eq!(*rig.reported.lock().unwrap(), 1, "each frame is reported in both ways");

            rig.air.radio.lock().unwrap().away = Some((Instant::now(), Instant::now() + Duration::from_secs(5)));
            assert!(rig.queue.push(vec![0; 1000], false));
            let before = rig.to_car.lock().unwrap().calls.1;
            sleep(Duration::from_secs(2)).await;
            let sent = rig.to_car.lock().unwrap().calls.1 - before;
            assert_eq!(sent > 15, tuned, "tuned {tuned}: {sent} packets into the silence");
        }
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

        println!("a ping behind 2 MB of video takes {:?}", start.elapsed());
        // At most the 128 kB that are on their way already.
        assert!(start.elapsed() < 200 * MS, "{:?}", start.elapsed());
    }

    #[tokio::test(start_paused = true)]
    async fn a_frame_leaves_in_as_few_send_calls_as_possible() {
        let rig = rig(5000.0, 1).await;
        // 2 to 30 kB, 16 kB on average, in a shuffled order.
        let size = |number: u32| 2_000 + (number * 7919 % 53) as usize * 538;
        rig.stream(0, 60, size).await;
        let before = rig.to_car.lock().unwrap().calls;
        rig.stream(60, 600, size).await;
        let after = rig.to_car.lock().unwrap().calls;

        let calls = after.0 - before.0;
        // quinn puts 10 packets into a call, with 1415 bytes of video in each.
        let least: u64 = (60..660).map(|n| (size(n) + 4).div_ceil(1415).div_ceil(10) as u64).sum();
        println!("{calls} calls for {} packets in 600 frames, {least} would do", after.1 - before.1);
        assert!(calls <= least * 11 / 10, "{calls} calls, {least} would do");
    }
}
