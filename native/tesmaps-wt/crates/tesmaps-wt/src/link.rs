//! Pause-tolerant QUIC congestion controller and silence probes for `CongestionMode::Hotspot`.
//!
//! On a single-user phone-to-car hotspot link, Wi-Fi radios pause for 25-1000 ms. A standard
//! congestion controller interprets the lost packets as queue overflow and collapses its window,
//! leaving only exponentially backing-off PTO probes to discover the radio has returned.
//! In `Hotspot` mode, QUIC's window stays open, only the video stream caps its in-QUIC bytes via
//! [`LinkState::video_limit`], and small 1-byte probes go out while the car owes an ACK.

use std::any::Any;
use std::future::Future;
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::task::{ready, Context, Poll};
use std::time::{Duration, Instant};
use tokio::time::{Instant as TokioInstant, Sleep};
use wtransport::quinn::congestion::{Controller, ControllerFactory};
use wtransport::quinn::Connection;

/// Maximum video bytes kept in QUIC simultaneously (128 KiB: ~1/8 s at 8 Mbit/s, enough for
/// 20 Mbit/s at 50 ms RTT) so control pings, touches, and probes are never stuck behind video.
pub(crate) const MAX_VIDEO: u64 = 128 * 1024;
/// Floor video budget: room for a frame and its successor even on a lossy link.
const MIN_VIDEO: u64 = 64 * 1024;
/// QUIC's own congestion window stays well above video so probes/control/repairs are never blocked.
const WINDOW: u64 = 8 * MAX_VIDEO;
/// Silence between ACKs longer than this indicates a radio pause rather than queue overflow.
const PAUSE: Duration = Duration::from_millis(20);
/// Initial RTT estimate for Hotspot mode: a lost first handshake packet retries after 3 * INITIAL_RTT.
pub(crate) const INITIAL_RTT: Duration = Duration::from_millis(100);

/// One-byte datagram ignored by the web client whose ACK proves the radio has returned.
pub(crate) const PROBE: [u8; 1] = [0];
/// Longer than a healthy link needs for an ACK (receivers may delay ACKs up to ~25 ms).
const FIRST_PROBE: Duration = Duration::from_millis(30);

/// Dense probes initially (minimizing picture freeze) and sparser probes during long outages.
fn probe_interval(silence: Duration) -> Duration {
    (silence / 32).clamp(Duration::from_millis(8), Duration::from_millis(100))
}

/// Shared state between a connection's congestion controller and the video pacing loop.
pub(crate) struct LinkState {
    video_limit: AtomicU64,
    bounded: bool,
    has_probes: bool,
    start: Instant,
    /// Timestamp of the last ACK, in microseconds since `start`.
    heard_us: AtomicU64,
}

impl LinkState {
    pub(crate) fn of(connection: &Connection) -> Arc<Self> {
        match connection.congestion_state().into_any().downcast::<Hotspot>() {
            Ok(controller) => controller.state,
            // Stock CUBIC or TesmapsBbr: QUIC's own controller paces video; probes stay off.
            Err(_) => Arc::new(Self {
                video_limit: AtomicU64::new(u64::MAX),
                bounded: false,
                has_probes: false,
                ..Self::new(Instant::now())
            }),
        }
    }

    fn new(start: Instant) -> Self {
        Self {
            video_limit: AtomicU64::new(MAX_VIDEO),
            bounded: true,
            has_probes: true,
            start,
            heard_us: AtomicU64::new(0),
        }
    }

    /// True when the video sender must enforce [`Self::video_limit`] chunk pacing (`Hotspot` mode).
    pub(crate) fn is_bounded(&self) -> bool {
        self.bounded
    }

    /// True when the video sender should emit silence probes while frames are unacknowledged.
    pub(crate) fn has_probes(&self) -> bool {
        self.has_probes
    }

    /// Bytes of video allowed inside QUIC simultaneously.
    pub(crate) fn video_limit(&self) -> u64 {
        self.video_limit.load(Ordering::Relaxed)
    }

    fn heard_at(&self) -> Instant {
        self.start + Duration::from_micros(self.heard_us.load(Ordering::Relaxed))
    }
}

/// Schedules 1-byte silence probes while the peer owes acknowledgements.
pub(crate) struct Probes {
    link: Arc<LinkState>,
    timer: Pin<Box<Sleep>>,
    waiting_since: Option<Instant>,
    last: Option<Instant>,
}

impl Probes {
    pub(crate) fn new(link: Arc<LinkState>) -> Self {
        let timer = Box::pin(tokio::time::sleep(Duration::ZERO));
        Self {
            link,
            timer,
            waiting_since: None,
            last: None,
        }
    }

    /// Resolves when the next probe should be sent. `waiting`: the car owes an ACK.
    pub(crate) fn poll_due(&mut self, waiting: bool, cx: &mut Context<'_>) -> Poll<()> {
        if !waiting {
            self.waiting_since = None;
            return Poll::Pending;
        }
        loop {
            let now = TokioInstant::now().into_std();
            let silent_since = (*self.waiting_since.get_or_insert(now)).max(self.link.heard_at());
            let due = match self.last {
                Some(last) if last >= silent_since => last + probe_interval(last - silent_since),
                _ => silent_since + FIRST_PROBE,
            };
            if now >= due {
                self.last = Some(now);
                return Poll::Ready(());
            }
            self.timer.as_mut().reset(due.into());
            ready!(self.timer.as_mut().poll(cx));
        }
    }
}

/// Factory for the pause-tolerant Hotspot congestion controller.
pub(crate) struct HotspotConfig;

impl ControllerFactory for HotspotConfig {
    fn build(self: Arc<Self>, now: Instant, mtu: u16) -> Box<dyn Controller> {
        let state = Arc::new(LinkState::new(now));
        Box::new(Hotspot {
            state,
            mtu: u64::from(mtu),
            last_ack: now,
            radio_back: now,
            last_cut: now,
        })
    }
}

/// Ignores radio pauses and limits only video when packets are lost among steady ACKs.
/// Keeps QUIC's window open so probes, control messages, and repairs are never blocked.
#[derive(Clone)]
pub(crate) struct Hotspot {
    state: Arc<LinkState>,
    mtu: u64,
    last_ack: Instant,
    /// End of the last silence; losses sent before it are from the pause, not queue overflow.
    radio_back: Instant,
    last_cut: Instant,
}

impl Controller for Hotspot {
    fn on_end_acks(
        &mut self,
        now: Instant,
        _in_flight: u64,
        _app_limited: bool,
        _largest: Option<u64>,
    ) {
        if now.saturating_duration_since(self.last_ack) > PAUSE {
            self.radio_back = now;
        }
        self.last_ack = now;
        let heard = now.saturating_duration_since(self.state.start);
        self.state
            .heard_us
            .store(heard.as_micros() as u64, Ordering::Relaxed);
        // Grow slowly so an under-provisioned link does not oscillate into repeated losses.
        let limit = (self.state.video_limit() + self.mtu / 8).min(MAX_VIDEO);
        self.state.video_limit.store(limit, Ordering::Relaxed);
    }

    fn on_congestion_event(
        &mut self,
        now: Instant,
        sent: Instant,
        _persistent: bool,
        _lost_bytes: u64,
    ) {
        // One queue overflow loses multiple packets; ignore subsequent losses from the same burst.
        if sent <= self.radio_back || sent <= self.last_cut {
            return;
        }
        self.last_cut = now;
        let limit = (self.state.video_limit() * 7 / 10).max(MIN_VIDEO);
        self.state.video_limit.store(limit, Ordering::Relaxed);
    }

    fn on_mtu_update(&mut self, new_mtu: u16) {
        self.mtu = u64::from(new_mtu);
    }

    fn window(&self) -> u64 {
        WINDOW
    }

    fn clone_box(&self) -> Box<dyn Controller> {
        Box::new(self.clone())
    }

    fn initial_window(&self) -> u64 {
        WINDOW
    }

    fn into_any(self: Box<Self>) -> Box<dyn Any> {
        self
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn controller(now: Instant) -> (Box<dyn Controller>, Arc<LinkState>) {
        let link = Arc::new(HotspotConfig).build(now, 1452);
        let state = link
            .clone_box()
            .into_any()
            .downcast::<Hotspot>()
            .unwrap()
            .state;
        (link, state)
    }

    const MS: Duration = Duration::from_millis(1);

    #[test]
    fn a_radio_pause_does_not_limit_the_video() {
        let start = Instant::now();
        let (mut link, state) = controller(start);
        link.on_end_acks(start + 5 * MS, 0, false, None);

        // 300 ms of silence; the first answer shows that all packets of the pause are gone.
        link.on_end_acks(start + 305 * MS, 0, false, None);
        link.on_congestion_event(start + 305 * MS, start + 290 * MS, true, 300_000);

        assert_eq!(state.video_limit(), MAX_VIDEO);
    }

    #[test]
    fn losses_among_steady_answers_limit_the_video_once_per_overflow() {
        let start = Instant::now();
        let (mut link, state) = controller(start);
        for ms in 1..20 {
            link.on_end_acks(start + ms * MS, 0, false, None);
        }

        link.on_congestion_event(start + 20 * MS, start + 15 * MS, false, 1452);
        link.on_congestion_event(start + 21 * MS, start + 16 * MS, false, 1452);

        assert_eq!(state.video_limit(), MAX_VIDEO * 7 / 10);
    }

    #[test]
    fn the_limit_keeps_room_for_a_frame_and_grows_back() {
        let start = Instant::now();
        let (mut link, state) = controller(start);
        for ms in 1..200 {
            link.on_end_acks(start + ms * MS, 0, false, None);
            link.on_congestion_event(start + ms * MS, start + ms * MS, false, 1452);
        }
        assert_eq!(state.video_limit(), MIN_VIDEO);

        for ms in 200..8000 {
            link.on_end_acks(start + ms * MS, 0, false, None);
        }
        assert_eq!(state.video_limit(), MAX_VIDEO);
    }

    /// The probes in `length` of silence, as ms since its start.
    async fn probe_times(length: Duration) -> Vec<u64> {
        let mut probes = Probes::new(Arc::new(LinkState::new(TokioInstant::now().into_std())));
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

        assert!(
            (30..=32).contains(&times[0]),
            "first probe after {} ms",
            times[0]
        );
        assert!(times[1] - times[0] <= 10);
        assert!(times.len() < 250, "{} probes in 10 s", times.len());
        let widest = times.windows(2).map(|w| w[1] - w[0]).max().unwrap();
        assert!(widest <= 102, "{widest} ms between two probes");
    }

    #[tokio::test(start_paused = true)]
    async fn no_probe_without_video_in_flight() {
        let mut probes = Probes::new(Arc::new(LinkState::new(TokioInstant::now().into_std())));
        let due = std::future::poll_fn(|cx| probes.poll_due(false, cx));

        assert!(tokio::time::timeout(Duration::from_secs(60), due)
            .await
            .is_err());
    }
}
