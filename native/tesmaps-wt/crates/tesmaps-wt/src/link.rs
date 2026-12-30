//! How QUIC behaves on the hotspot link between phone and car.
//!
//! The link has one user, and its trouble is a radio that goes away for 25 to 1000 ms (docs/perf-10x/plan.md). The
//! usual rules make that worse. A congestion controller takes the lost packets for a full queue and closes its window,
//! so nothing is sent that could show that the radio is back. What is left is the probe timeout, which doubles each
//! time. So here a pause does not close the window, and small probes go out while the car owes us an answer.

use std::any::Any;
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{ready, Context, Poll};
use std::time::{Duration, Instant};
use tokio::time::{Instant as TokioInstant, Sleep};
use wtransport::quinn::congestion::{Controller, ControllerFactory};
use wtransport::quinn::{IdleTimeout, TransportConfig};

/// Video that QUIC holds for the car, sent or not. Frames beyond it wait in our own queue, where a keyframe can
/// replace them. Half a second at 8 Mbit/s, and below the 600 packets that a Wi-Fi driver typically queues.
pub const SEND_WINDOW: u64 = 512 * 1024;
/// Never reached by the video, whose limit is `SEND_WINDOW`, so that probes and touch answers always get out.
const MAX_WINDOW: u64 = 2 * SEND_WINDOW;
/// Enough for a frame and its successor, also on a link that is too slow.
const MIN_WINDOW: u64 = 64 * 1024;
/// Acknowledgements that stay away this long mean a radio pause and not a full queue.
const PAUSE: Duration = Duration::from_millis(20);

/// Until the first answer. A lost first packet is repeated after three times this, so the 333 ms that QUIC assumes for
/// the whole internet would cost a second when the car connects.
const INITIAL_RTT: Duration = Duration::from_millis(100);

pub(crate) fn transport_config() -> TransportConfig {
    let mut config = TransportConfig::default();
    config
        .keep_alive_interval(Some(Duration::from_secs(5)))
        .max_idle_timeout(Some(IdleTimeout::try_from(Duration::from_secs(20)).expect("20 s is a valid timeout")))
        .initial_rtt(INITIAL_RTT)
        .send_window(SEND_WINDOW)
        .congestion_controller_factory(Arc::new(HotspotConfig));
    config
}

/// One byte that a page never reads. The answer to it shows that the radio is back.
pub(crate) const PROBE: [u8; 1] = [0];
/// Longer than a healthy link needs for an acknowledgement, which a receiver may hold back for 25 ms.
const FIRST_PROBE: Duration = Duration::from_millis(30);

/// Fine steps at first, because each is a delay of the picture, and wider ones in a long outage.
fn probe_interval(silence: Duration) -> Duration {
    (silence / 32).clamp(Duration::from_millis(8), Duration::from_millis(100))
}

/// Decides when to ask the car for a sign of life.
pub(crate) struct Probes {
    timer: Pin<Box<Sleep>>,
    silent_since: Option<TokioInstant>,
}

impl Probes {
    pub fn new() -> Self {
        Self { timer: Box::pin(tokio::time::sleep(Duration::ZERO)), silent_since: None }
    }

    /// The car has answered.
    pub fn answered(&mut self) {
        self.silent_since = None;
    }

    /// Ready when a probe is due. `waiting`: the car owes an acknowledgement.
    pub fn poll_due(&mut self, waiting: bool, cx: &mut Context<'_>) -> Poll<()> {
        if !waiting {
            self.silent_since = None;
            return Poll::Pending;
        }
        let now = TokioInstant::now();
        let Some(since) = self.silent_since else {
            self.silent_since = Some(now);
            self.timer.as_mut().reset(now + FIRST_PROBE);
            return self.timer.as_mut().poll(cx);
        };
        ready!(self.timer.as_mut().poll(cx));
        self.timer.as_mut().reset(now + probe_interval(now - since));
        Poll::Ready(())
    }
}

pub(crate) struct HotspotConfig;

impl ControllerFactory for HotspotConfig {
    fn build(self: Arc<Self>, now: Instant, mtu: u16) -> Box<dyn Controller> {
        Box::new(Hotspot {
            window: MAX_WINDOW,
            mtu: u64::from(mtu),
            last_ack: now,
            radio_back: now,
            last_cut: now,
        })
    }
}

/// A window that ignores radio pauses and shrinks only when packets are lost while others arrive.
#[derive(Clone)]
struct Hotspot {
    window: u64,
    mtu: u64,
    last_ack: Instant,
    /// The end of the last silence. Whatever was sent before it was lost to the pause, not to a full queue.
    radio_back: Instant,
    last_cut: Instant,
}

impl Controller for Hotspot {
    fn on_end_acks(&mut self, now: Instant, _in_flight: u64, _app_limited: bool, _largest: Option<u64>) {
        if now.saturating_duration_since(self.last_ack) > PAUSE {
            self.radio_back = now;
        }
        self.last_ack = now;
        // Slowly: on a link that is too slow for the video, faster growth only loses more packets.
        self.window = (self.window + self.mtu / 8).min(MAX_WINDOW);
    }

    fn on_congestion_event(&mut self, now: Instant, sent: Instant, _persistent: bool, _lost_bytes: u64) {
        // One queue overflow loses many packets. Those sent before the last cut belong to the same one.
        if sent <= self.radio_back || sent <= self.last_cut {
            return;
        }
        self.last_cut = now;
        self.window = (self.window * 7 / 10).max(MIN_WINDOW);
    }

    fn on_mtu_update(&mut self, new_mtu: u16) {
        self.mtu = u64::from(new_mtu);
    }

    fn window(&self) -> u64 {
        self.window
    }

    fn clone_box(&self) -> Box<dyn Controller> {
        Box::new(self.clone())
    }

    fn initial_window(&self) -> u64 {
        MAX_WINDOW
    }

    fn into_any(self: Box<Self>) -> Box<dyn Any> {
        self
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn controller(now: Instant) -> Box<dyn Controller> {
        Arc::new(HotspotConfig).build(now, 1452)
    }

    const MS: Duration = Duration::from_millis(1);

    #[test]
    fn a_radio_pause_does_not_close_the_window() {
        let start = Instant::now();
        let mut link = controller(start);
        link.on_end_acks(start + 5 * MS, 0, false, None);

        // 300 ms of silence. The first answer shows that all packets of the pause are gone.
        link.on_end_acks(start + 305 * MS, 0, false, None);
        link.on_congestion_event(start + 305 * MS, start + 290 * MS, true, 300_000);

        assert_eq!(link.window(), MAX_WINDOW);
    }

    #[test]
    fn losses_among_steady_answers_shrink_the_window_once_per_overflow() {
        let start = Instant::now();
        let mut link = controller(start);
        for ms in 1..20 {
            link.on_end_acks(start + ms * MS, 0, false, None);
        }

        link.on_congestion_event(start + 20 * MS, start + 15 * MS, false, 1452);
        link.on_congestion_event(start + 21 * MS, start + 16 * MS, false, 1452);

        assert_eq!(link.window(), MAX_WINDOW * 7 / 10);
    }

    #[test]
    fn the_window_keeps_room_for_a_frame_and_grows_back() {
        let start = Instant::now();
        let mut link = controller(start);
        for ms in 1..200 {
            link.on_end_acks(start + ms * MS, 0, false, None);
            link.on_congestion_event(start + ms * MS, start + ms * MS, false, 1452);
        }
        assert_eq!(link.window(), MIN_WINDOW);

        for ms in 200..8000 {
            link.on_end_acks(start + ms * MS, 0, false, None);
        }
        assert_eq!(link.window(), MAX_WINDOW);
    }

    /// The probes in `length` of silence, as ms since its start.
    async fn probe_times(length: Duration) -> Vec<u64> {
        let mut probes = Probes::new();
        let start = TokioInstant::now();
        let mut times = Vec::new();
        let _ = tokio::time::timeout(length, async {
            loop {
                std::future::poll_fn(|cx| probes.poll_due(true, cx)).await;
                times.push(start.elapsed().as_millis() as u64);
            }
        })
        .await;
        times
    }

    #[tokio::test(start_paused = true)]
    async fn probes_start_after_a_short_wait_and_get_rarer_in_a_long_outage() {
        let times = probe_times(Duration::from_secs(10)).await;

        assert!((30..=32).contains(&times[0]), "first probe after {} ms", times[0]);
        assert!(times[1] - times[0] <= 10);
        assert!(times.len() < 250, "{} probes in 10 s", times.len());
        let widest = times.windows(2).map(|w| w[1] - w[0]).max().unwrap();
        assert!(widest <= 102, "{widest} ms between two probes");
    }

    #[tokio::test(start_paused = true)]
    async fn no_probe_without_video_in_flight() {
        let mut probes = Probes::new();
        let due = std::future::poll_fn(|cx| probes.poll_due(false, cx));

        assert!(tokio::time::timeout(Duration::from_secs(60), due).await.is_err());
    }
}
