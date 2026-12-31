//! Low-latency BBR congestion controller for Quinn/WebTransport video streaming.
//!
//! `quinn-proto` 0.11's built-in experimental `Bbr` has two defects that hurt interactive
//! video over cabin Wi-Fi and loopback:
//! 1. `is_min_rtt_expired()` defaults to `true` when `probe_rtt_last_started_at` is `None`, forcing
//!    every fresh connection immediately into a 200 ms `ProbeRtt` stall (`cwnd = 4 * MTU`) right
//!    after handshake.
//! 2. `BandwidthEstimation::on_ack()` computes `ack_rate` from single-packet bytes over the
//!    inter-batch timestamp delta; when multiple packets are ACKed in one frame with the same `now`,
//!    subsequent packets see `delta == 0` and bandwidth is underestimated by 10-20x.
//!
//! This module implements a clean BBR controller (Startup -> Drain -> ProbeBw -> ProbeRtt) over
//! `wtransport::quinn::congestion::Controller` with:
//! - Instantaneous per-ACK RTT sampling (`now - sent`, falling back to `rtt.get()`), so `min_rtt`
//!   never freezes on `RttEstimator::min()` and `ProbeRtt` adapts upward if path RTT rises,
//! - Delivery-rate estimation over full-RTT windows bounded by `max(ack_elapsed, send_elapsed)`
//!   with idle/quiescence anchor resets (preventing both A-MPDU burst BW spikes and still-map pause
//!   BW collapse),
//! - Bounded Google-BBR ACK-aggregation (`max_extra_acked`) headroom so 802.11 A-MPDU Wi-Fi bursts
//!   and host GSO/batching never starve the pipeline while preventing megabyte CUBIC bufferbloat,
//! - Two-phase BBR loss recovery (`Conservation` -> `Growth`) with packet-conservation floor
//!   (`in_flight + acked`) so continuous 5-10% Wi-Fi loss does not collapse `cwnd` to `4 * MTU`,
//!   plus mild bounded ECN CE reaction.

use quinn_proto::RttEstimator;
use std::any::Any;
use std::sync::Arc;
use std::time::{Duration, Instant};
use wtransport::quinn::congestion::{Controller, ControllerFactory, ControllerMetrics};

const BASE_DATAGRAM_SIZE: u64 = 1200;
/// 64 packets (~76-92 KiB): launches an initial 1080p keyframe smoothly without router bloat.
const DEFAULT_INITIAL_WINDOW_PACKETS: u64 = 64;
const MIN_CWND_PACKETS: u64 = 4;
/// Minimum `target_cwnd` during active streaming (`Startup`/`Drain`/`ProbeBw`): 96 KiB fits a full
/// 1080p60 keyframe (60-90 KiB) or 3 P-frames in a single RTT on app-limited video where `max_bw`
/// tracks the 13 Mbps video bitrate rather than Wi-Fi link capacity, while still capping standing
/// queues 10-15x below CUBIC's 1-2 MiB bufferbloat. Loss recovery, ECN CE, persistent congestion,
/// and saturated `ProbeRtt` can still reduce `window()` down toward `min_cwnd`.
const VIDEO_BURST_FLOOR_CWND: u64 = 96 * 1024;

/// BBR Startup cwnd gain (`2 / ln(2)` ≈ 2.885).
const STARTUP_CWND_GAIN: f64 = 2.885;
/// ProbeBw 8-phase cwnd gain cycle centered on RFC BBR's `2.0 * BDP`.
const PROBE_BW_CWND_GAINS: [f64; 8] = [2.25, 1.5, 2.0, 2.0, 2.0, 2.0, 2.0, 2.0];

const STARTUP_GROWTH_TARGET: f64 = 1.25;
const STARTUP_FULL_BW_ROUNDS: u8 = 3;
const BW_FILTER_ROUNDS: u64 = 10;
const EXTRA_ACKED_FILTER_ROUNDS: u64 = 10;
/// Cap ACK-aggregation headroom at 128 KiB (~2 video frames) so Wi-Fi A-MPDU bursts stay pipelined
/// without ever growing into megabyte bufferbloat that spikes control ping / touch tail latency.
const MAX_EXTRA_ACKED_BYTES: u64 = 128 * 1024;

const MIN_RTT_EXPIRY: Duration = Duration::from_secs(10);
const PROBE_RTT_DURATION: Duration = Duration::from_millis(200);
/// Floor on bandwidth sampling interval so sub-100us loopback jitter cannot skew rate estimates.
/// On Wi-Fi paths where `min_rtt > 100us`, the full `min_rtt` is always required before sampling.
const MIN_BW_SAMPLE_INTERVAL: Duration = Duration::from_micros(100);
/// Mild bounded ECN CE step (keep 85% of cwnd, at most once per round).
const ECN_CWND_NUMERATOR: u64 = 85;
const ECN_CWND_DENOMINATOR: u64 = 100;

/// Configuration factory for [`TesmapsBbr`].
#[derive(Debug, Clone)]
pub struct TesmapsBbrConfig {
    initial_window: u64,
}

impl Default for TesmapsBbrConfig {
    fn default() -> Self {
        Self {
            initial_window: DEFAULT_INITIAL_WINDOW_PACKETS * BASE_DATAGRAM_SIZE,
        }
    }
}

impl TesmapsBbrConfig {
    pub fn initial_window(&mut self, bytes: u64) -> &mut Self {
        self.initial_window = bytes;
        self
    }
}

impl ControllerFactory for TesmapsBbrConfig {
    fn build(self: Arc<Self>, now: Instant, current_mtu: u16) -> Box<dyn Controller> {
        Box::new(TesmapsBbr::new(self, now, current_mtu))
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Mode {
    Startup,
    Drain,
    ProbeBw,
    ProbeRtt,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RecoveryState {
    /// Normal operation (no active packet-loss conservation cap).
    NotInRecovery,
    /// First RTT after loss: preserve `in_flight + acked` while subtracting lost bytes.
    Conservation,
    /// Subsequent RTT in recovery: grow `recovery_window` by `acked` until `recovery_end_pn` is ACKed.
    Growth,
}

/// Sliding-window maximum filter tracking the peak value over the last `window_rounds` rounds.
#[derive(Debug, Clone)]
struct WindowedMax {
    window_rounds: u64,
    entries: [(u64, u64); 3], // (round, value)
}

impl WindowedMax {
    fn new(window_rounds: u64) -> Self {
        Self {
            window_rounds,
            entries: [(0, 0); 3],
        }
    }

    #[inline]
    fn get(&self) -> u64 {
        self.entries[0].1
    }

    fn reset(&mut self) {
        self.entries = [(0, 0); 3];
    }

    fn update(&mut self, round: u64, val: u64) {
        if val >= self.entries[0].1 || round.saturating_sub(self.entries[2].0) > self.window_rounds
        {
            self.entries = [(round, val); 3];
            return;
        }
        if val >= self.entries[1].1 {
            self.entries[1] = (round, val);
            self.entries[2] = (round, val);
        } else if val >= self.entries[2].1 {
            self.entries[2] = (round, val);
        }

        if round.saturating_sub(self.entries[0].0) > self.window_rounds {
            self.entries[0] = self.entries[1];
            self.entries[1] = self.entries[2];
            self.entries[2] = (round, val);
            if round.saturating_sub(self.entries[0].0) > self.window_rounds {
                self.entries[0] = self.entries[1];
                self.entries[1] = self.entries[2];
            }
        } else if self.entries[1].0 == self.entries[0].0
            && round.saturating_sub(self.entries[0].0) > self.window_rounds / 4
        {
            self.entries[1] = (round, val);
            self.entries[2] = (round, val);
        } else if self.entries[2].0 == self.entries[1].0
            && round.saturating_sub(self.entries[1].0) > self.window_rounds / 2
        {
            self.entries[2] = (round, val);
        }
    }
}

/// Tracks ACK aggregation burst height (e.g., Wi-Fi 802.11 A-MPDU or host GSO/batching) per
/// Google BBR so `cwnd` includes bounded burst headroom without starving throughput.
#[derive(Debug, Clone)]
struct AckAggregation {
    epoch_start: Option<Instant>,
    epoch_acked: u64,
    max_extra_acked: WindowedMax,
}

impl AckAggregation {
    fn new() -> Self {
        Self {
            epoch_start: None,
            epoch_acked: 0,
            max_extra_acked: WindowedMax::new(EXTRA_ACKED_FILTER_ROUNDS),
        }
    }

    fn update(&mut self, now: Instant, acked: u64, round: u64, max_bw_bps: u64) -> u64 {
        if acked == 0 || max_bw_bps == 0 {
            return 0;
        }
        let elapsed = self
            .epoch_start
            .map(|start| now.saturating_duration_since(start))
            .unwrap_or(Duration::ZERO);
        let expected = ((u128::from(max_bw_bps) * elapsed.as_nanos()) / 1_000_000_000u128) as u64;

        if self.epoch_start.is_none() || self.epoch_acked <= expected {
            self.epoch_start = Some(now);
            self.epoch_acked = acked;
            let extra = acked.min(MAX_EXTRA_ACKED_BYTES);
            self.max_extra_acked.update(round, extra);
            return extra;
        }

        self.epoch_acked = self.epoch_acked.saturating_add(acked);
        let extra = self
            .epoch_acked
            .saturating_sub(expected)
            .min(MAX_EXTRA_ACKED_BYTES);
        self.max_extra_acked.update(round, extra);
        extra
    }

    #[inline]
    fn headroom(&self) -> u64 {
        self.max_extra_acked.get()
    }

    fn reset(&mut self) {
        self.max_extra_acked.reset();
    }

    fn reset_epoch(&mut self) {
        self.epoch_start = None;
        self.epoch_acked = 0;
    }
}

#[derive(Debug, Clone)]
pub struct TesmapsBbr {
    config: Arc<TesmapsBbrConfig>,
    current_mtu: u64,
    min_cwnd: u64,
    init_cwnd: u64,
    cwnd: u64,
    mode: Mode,

    // Delivery-rate estimation over full-RTT windows bounded by max(ack_elapsed, send_elapsed).
    delivered_bytes: u64,
    batch_acked_bytes: u64,
    batch_min_rtt: Option<Duration>,
    sample_start_delivered: u64,
    sample_start_time: Instant,
    prev_window_max_sent: Option<Instant>,
    window_max_sent: Option<Instant>,
    idle_since_last_ack: bool,
    max_bw: WindowedMax, // bytes per second
    ack_agg: AckAggregation,

    // Round-trip counting & Startup exit tracking.
    round_count: u64,
    max_sent_pn: u64,
    max_acked_pn: u64,
    current_round_end_pn: u64,
    full_bw_reached: bool,
    bw_at_last_round: u64,
    rounds_without_growth: u8,

    // ProbeBw cycle state.
    cycle_idx: usize,
    cycle_stamp: Instant,

    // min_rtt & ProbeRtt state (anchored at creation; refreshed from per-ACK instantaneous RTT).
    min_rtt: Option<Duration>,
    min_rtt_stamp: Instant,
    /// Minimum RTT observed on naturally drained (`in_flight == 0`) flights since `min_rtt_stamp`.
    /// Lets app-limited 60 fps video refresh `min_rtt` at 10s expiry without a 200 ms `ProbeRtt` stall.
    unloaded_min_rtt: Option<Duration>,
    probe_rtt_done_stamp: Option<Instant>,
    probe_rtt_min_rtt: Option<Duration>,

    // Two-phase BBR loss recovery & ECN CE state.
    recovery_state: RecoveryState,
    recovery_end_pn: u64,
    recovery_window: u64,
    batch_lost_bytes: u64,
    batch_ecn_ce: bool,
    last_ecn_round: Option<u64>,
    ecn_cwnd_cap: Option<u64>,
}

impl TesmapsBbr {
    pub fn new(config: Arc<TesmapsBbrConfig>, now: Instant, current_mtu: u16) -> Self {
        let mtu = u64::from(current_mtu).max(BASE_DATAGRAM_SIZE);
        let min_cwnd = MIN_CWND_PACKETS * mtu;
        let init_cwnd = config.initial_window.max(min_cwnd);
        Self {
            config,
            current_mtu: mtu,
            min_cwnd,
            init_cwnd,
            cwnd: init_cwnd,
            mode: Mode::Startup,
            delivered_bytes: 0,
            batch_acked_bytes: 0,
            batch_min_rtt: None,
            sample_start_delivered: 0,
            sample_start_time: now,
            prev_window_max_sent: None,
            window_max_sent: None,
            idle_since_last_ack: true,
            max_bw: WindowedMax::new(BW_FILTER_ROUNDS),
            ack_agg: AckAggregation::new(),
            round_count: 0,
            max_sent_pn: 0,
            max_acked_pn: 0,
            current_round_end_pn: 0,
            full_bw_reached: false,
            bw_at_last_round: 0,
            rounds_without_growth: 0,
            cycle_idx: 0,
            cycle_stamp: now,
            min_rtt: None,
            min_rtt_stamp: now,
            unloaded_min_rtt: None,
            probe_rtt_done_stamp: None,
            probe_rtt_min_rtt: None,
            recovery_state: RecoveryState::NotInRecovery,
            recovery_end_pn: 0,
            recovery_window: init_cwnd,
            batch_lost_bytes: 0,
            batch_ecn_ce: false,
            last_ecn_round: None,
            ecn_cwnd_cap: None,
        }
    }

    #[inline]
    fn bdp(&self) -> u64 {
        let bw = self.max_bw.get();
        let Some(rtt) = self.min_rtt else {
            return 0;
        };
        if bw == 0 || rtt.is_zero() {
            return 0;
        }
        ((u128::from(bw) * rtt.as_nanos()) / 1_000_000_000u128) as u64
    }

    #[inline]
    fn target_cwnd(&self, gain: f64, extra_acked: u64) -> u64 {
        let floor = if gain >= 1.0 {
            VIDEO_BURST_FLOOR_CWND.max(self.min_cwnd)
        } else {
            self.min_cwnd
        };
        let bdp = self.bdp();
        if bdp == 0 {
            return self.init_cwnd.max(floor);
        }
        let quantum = 3 * self.current_mtu;
        let scaled = (bdp as f64 * gain) as u64;
        scaled
            .saturating_add(extra_acked)
            .saturating_add(quantum)
            .max(floor)
    }

    #[inline]
    fn current_cwnd_gain(&self) -> f64 {
        match self.mode {
            Mode::Startup => STARTUP_CWND_GAIN,
            Mode::Drain => 1.0,
            Mode::ProbeBw => PROBE_BW_CWND_GAINS[self.cycle_idx],
            Mode::ProbeRtt => 0.75,
        }
    }

    fn reset_bw_sample_anchor(&mut self, now: Instant) {
        self.sample_start_time = now;
        self.sample_start_delivered = self.delivered_bytes;
        self.prev_window_max_sent = Some(now);
        self.window_max_sent = None;
        self.ack_agg.reset_epoch();
    }

    fn update_min_rtt(&mut self, now: Instant, sample_rtt: Option<Duration>, in_flight: u64) {
        let Some(sample) = sample_rtt.filter(|d| !d.is_zero()) else {
            return;
        };

        if self.mode == Mode::ProbeRtt {
            self.probe_rtt_min_rtt = Some(match self.probe_rtt_min_rtt {
                Some(cur) => cur.min(sample),
                None => sample,
            });
        }

        if in_flight == 0 {
            self.unloaded_min_rtt = Some(match self.unloaded_min_rtt {
                Some(cur) => cur.min(sample),
                None => sample,
            });
        }

        match self.min_rtt {
            None => {
                self.min_rtt = Some(sample);
                self.min_rtt_stamp = now;
                self.unloaded_min_rtt = None;
            }
            Some(cur) if sample <= cur => {
                self.min_rtt = Some(sample);
                self.min_rtt_stamp = now;
                self.unloaded_min_rtt = None;
            }
            Some(_) => {}
        }
    }

    fn update_bandwidth(&mut self, now: Instant, app_limited: bool) {
        let ack_elapsed = now.saturating_duration_since(self.sample_start_time);
        // Always require at least one full `min_rtt` (floored at 100us for loopback) before
        // publishing a delivery-rate sample so compressed A-MPDU ACK bursts arriving shortly after
        // a window reset cannot divide a burst by a tiny sub-RTT interval.
        let min_window = self
            .min_rtt
            .unwrap_or(MIN_BW_SAMPLE_INTERVAL)
            .max(MIN_BW_SAMPLE_INTERVAL);

        if ack_elapsed < min_window {
            return;
        }

        let delta_bytes = self
            .delivered_bytes
            .saturating_sub(self.sample_start_delivered);
        let send_elapsed = match (self.prev_window_max_sent, self.window_max_sent) {
            (Some(prev), Some(curr)) => curr.saturating_duration_since(prev),
            _ => Duration::ZERO,
        };
        let interval = ack_elapsed.max(send_elapsed);

        if delta_bytes > 0 && !interval.is_zero() {
            let bw_bps =
                ((u128::from(delta_bytes) * 1_000_000_000u128) / interval.as_nanos()) as u64;
            if !app_limited || bw_bps >= self.max_bw.get() {
                self.max_bw.update(self.round_count, bw_bps);
            }
        }

        self.sample_start_delivered = self.delivered_bytes;
        self.sample_start_time = now;
        if let Some(max_sent) = self.window_max_sent.take() {
            self.prev_window_max_sent = Some(max_sent);
        }
    }

    fn check_full_bw_reached(&mut self, app_limited: bool) {
        if self.full_bw_reached || app_limited {
            return;
        }
        let bw = self.max_bw.get();
        if bw == 0 {
            return;
        }
        let target = (self.bw_at_last_round as f64 * STARTUP_GROWTH_TARGET) as u64;
        if bw >= target {
            self.bw_at_last_round = bw;
            self.rounds_without_growth = 0;
            self.ack_agg.reset();
        } else {
            self.rounds_without_growth = self.rounds_without_growth.saturating_add(1);
            if self.rounds_without_growth >= STARTUP_FULL_BW_ROUNDS {
                self.full_bw_reached = true;
            }
        }
    }

    fn advance_mode(&mut self, now: Instant, in_flight: u64, is_round_start: bool) {
        match self.mode {
            Mode::Startup => {
                if self.full_bw_reached {
                    self.mode = Mode::Drain;
                }
            }
            Mode::Drain => {
                if in_flight <= self.target_cwnd(1.0, self.ack_agg.headroom()) {
                    self.enter_probe_bw(now);
                }
            }
            Mode::ProbeBw => {
                let rtt = self
                    .min_rtt
                    .unwrap_or(Duration::from_millis(1))
                    .max(Duration::from_micros(250));
                let phase_elapsed = now.saturating_duration_since(self.cycle_stamp) >= rtt;
                let gain = PROBE_BW_CWND_GAINS[self.cycle_idx];
                let should_advance = if gain < 2.0 {
                    // Drain phase ends early once queue drains near 1x BDP + aggregation burst.
                    phase_elapsed || in_flight <= self.target_cwnd(1.0, self.ack_agg.headroom())
                } else {
                    phase_elapsed
                };
                if should_advance {
                    self.cycle_idx = (self.cycle_idx + 1) % PROBE_BW_CWND_GAINS.len();
                    self.cycle_stamp = now;
                }
            }
            Mode::ProbeRtt => {
                let probe_cwnd = self.probe_rtt_cwnd();
                match self.probe_rtt_done_stamp {
                    None => {
                        if in_flight <= probe_cwnd + self.current_mtu {
                            self.probe_rtt_done_stamp = Some(now + PROBE_RTT_DURATION);
                        }
                    }
                    Some(done_at) if is_round_start && now >= done_at => {
                        // Adopt the fresh unloaded minimum RTT measured during ProbeRtt so
                        // `min_rtt` adapts upward if the underlying path latency increased.
                        if let Some(fresh_rtt) = self.probe_rtt_min_rtt.take() {
                            self.min_rtt = Some(fresh_rtt);
                        }
                        self.min_rtt_stamp = now;
                        self.probe_rtt_done_stamp = None;
                        if self.full_bw_reached {
                            self.enter_probe_bw(now);
                        } else {
                            self.mode = Mode::Startup;
                        }
                    }
                    Some(_) => {}
                }
            }
        }

        // Enter ProbeRtt only after MIN_RTT_EXPIRY (10s) without a fresh min_rtt sample AND only
        // when the pipe stayed backlogged (never naturally drained to `in_flight == 0`). When
        // app-limited video already drained the pipe between frames, adopt `unloaded_min_rtt`
        // directly so `min_rtt` adapts upward without stalling video at `4 * MTU` for 200 ms.
        if self.mode != Mode::ProbeRtt
            && self.min_rtt.is_some()
            && now.saturating_duration_since(self.min_rtt_stamp) >= MIN_RTT_EXPIRY
        {
            if let Some(unloaded_rtt) = self.unloaded_min_rtt.take() {
                self.min_rtt = Some(unloaded_rtt);
                self.min_rtt_stamp = now;
            } else {
                self.mode = Mode::ProbeRtt;
                self.probe_rtt_done_stamp = None;
                self.probe_rtt_min_rtt = None;
            }
        }
    }

    fn enter_probe_bw(&mut self, now: Instant) {
        self.mode = Mode::ProbeBw;
        // Start on a cruise phase (index 2 = 2.0x BDP) rather than immediate drain.
        self.cycle_idx = 2;
        self.cycle_stamp = now;
    }

    #[inline]
    fn probe_rtt_cwnd(&self) -> u64 {
        self.target_cwnd(0.75, 0).max(self.min_cwnd)
    }

    fn update_recovery(&mut self, acked: u64, in_flight: u64, is_round_start: bool) {
        let has_loss = self.batch_lost_bytes > 0;

        match self.recovery_state {
            RecoveryState::NotInRecovery => {
                if has_loss {
                    self.recovery_state = RecoveryState::Conservation;
                    self.recovery_end_pn = self.max_sent_pn;
                    self.current_round_end_pn = self.max_sent_pn;
                    // Conservation starts at max(cwnd - lost, in_flight + acked) so a single
                    // lost packet never halves cwnd, and packet conservation always holds.
                    self.recovery_window = self
                        .cwnd
                        .saturating_sub(self.batch_lost_bytes)
                        .max(in_flight.saturating_add(acked))
                        .max(self.min_cwnd);
                }
            }
            RecoveryState::Conservation | RecoveryState::Growth => {
                if self.recovery_state == RecoveryState::Conservation && is_round_start {
                    self.recovery_state = RecoveryState::Growth;
                }

                // Exit recovery once packets sent when recovery began are acknowledged;
                // do NOT push `recovery_end_pn` forward on every subsequent loss, which would
                // trap the sender in endless recovery under 5-10% random Wi-Fi loss.
                if self.max_acked_pn > self.recovery_end_pn {
                    self.recovery_state = RecoveryState::NotInRecovery;
                    if has_loss {
                        // Start a fresh bounded conservation round rather than decaying from old state.
                        self.recovery_state = RecoveryState::Conservation;
                        self.recovery_end_pn = self.max_sent_pn;
                        self.recovery_window = self
                            .cwnd
                            .saturating_sub(self.batch_lost_bytes)
                            .max(in_flight.saturating_add(acked))
                            .max(self.min_cwnd);
                    }
                    return;
                }

                // Subtract newly lost bytes, add newly acked bytes in Growth (and always maintain
                // the `in_flight + acked` packet-conservation floor so cwnd cannot decay to 4*MTU).
                let mut rwnd = self.recovery_window.saturating_sub(self.batch_lost_bytes);
                if self.recovery_state == RecoveryState::Growth {
                    rwnd = rwnd.saturating_add(acked);
                }
                self.recovery_window = rwnd
                    .max(in_flight.saturating_add(acked))
                    .max(self.min_cwnd);
            }
        }
    }

    fn update_cwnd(&mut self, acked: u64, in_flight: u64, excess_acked: u64, is_round_start: bool) {
        if self.mode == Mode::ProbeRtt {
            return;
        }

        let extra = if self.full_bw_reached {
            self.ack_agg.headroom()
        } else {
            excess_acked
        };
        let target = self.target_cwnd(self.current_cwnd_gain(), extra);

        if self.full_bw_reached {
            if self.cwnd < target {
                self.cwnd = (self.cwnd + acked).min(target);
            } else {
                // Bleed excess cwnd down smoothly toward target to keep standing queues tiny.
                self.cwnd = target.max(self.cwnd.saturating_sub(acked / 2));
            }
        } else if self.cwnd < target || self.delivered_bytes < self.init_cwnd {
            self.cwnd = (self.cwnd + acked).min(target.max(self.init_cwnd));
        }

        // Release the 1-round ECN cap once a full round has elapsed.
        if self.last_ecn_round.is_some_and(|r| self.round_count > r) {
            self.ecn_cwnd_cap = None;
        }

        self.cwnd = self.cwnd.max(self.min_cwnd);
        self.update_recovery(acked, in_flight, is_round_start);

        // Mild bounded reaction to ECN CE marks (at most once per round), applied after
        // `update_recovery` and held as a 1-round ceiling so it is not undone on the next ACK batch.
        if self.batch_ecn_ce && self.last_ecn_round != Some(self.round_count) {
            self.last_ecn_round = Some(self.round_count);
            let reduced = (self.cwnd * ECN_CWND_NUMERATOR / ECN_CWND_DENOMINATOR).max(self.min_cwnd);
            self.ecn_cwnd_cap = Some(reduced);
        }
        if let Some(cap) = self.ecn_cwnd_cap {
            self.cwnd = self.cwnd.min(cap).max(self.min_cwnd);
        }
    }

    fn record_ack_packet(&mut self, now: Instant, sent: Instant, bytes: u64, fallback_rtt: Duration) {
        self.batch_acked_bytes = self.batch_acked_bytes.saturating_add(bytes);
        self.window_max_sent = Some(match self.window_max_sent {
            Some(cur) => cur.max(sent),
            None => sent,
        });
        let inst_rtt = now.saturating_duration_since(sent);
        let sample = if !inst_rtt.is_zero() {
            inst_rtt
        } else {
            fallback_rtt
        };
        if !sample.is_zero() {
            self.batch_min_rtt = Some(match self.batch_min_rtt {
                Some(cur) => cur.min(sample),
                None => sample,
            });
        }
    }
}

impl Controller for TesmapsBbr {
    fn on_sent(&mut self, now: Instant, _bytes: u64, last_packet_number: u64) {
        self.max_sent_pn = last_packet_number;

        // Reset delivery-rate sampling anchor ONLY when resuming after true idle (in_flight == 0),
        // never while packets are still in flight (which would shrink send_elapsed across Wi-Fi stalls).
        if self.idle_since_last_ack {
            self.reset_bw_sample_anchor(now);
            self.idle_since_last_ack = false;
        }
    }

    fn on_ack(
        &mut self,
        now: Instant,
        sent: Instant,
        bytes: u64,
        _app_limited: bool,
        rtt: &RttEstimator,
    ) {
        // Use instantaneous per-packet RTT (`now - sent`), falling back to smoothed `rtt.get()`.
        // Never use `rtt.min()`, which is monotonically non-increasing for the connection lifetime
        // and would perpetually reset `min_rtt_stamp` and prevent ProbeRtt from adapting upward.
        self.record_ack_packet(now, sent, bytes, rtt.get());
    }

    fn on_end_acks(
        &mut self,
        now: Instant,
        in_flight: u64,
        app_limited: bool,
        largest_packet_num_acked: Option<u64>,
    ) {
        let acked = std::mem::take(&mut self.batch_acked_bytes);
        let batch_rtt = self.batch_min_rtt.take();
        self.delivered_bytes = self.delivered_bytes.saturating_add(acked);

        if let Some(largest) = largest_packet_num_acked {
            if largest > self.max_acked_pn {
                self.max_acked_pn = largest;
            }
        }

        let is_round_start = if acked > 0 && self.max_acked_pn > self.current_round_end_pn {
            self.current_round_end_pn = self.max_sent_pn;
            self.round_count = self.round_count.saturating_add(1);
            true
        } else {
            false
        };

        self.update_min_rtt(now, batch_rtt, in_flight);
        self.update_bandwidth(now, app_limited);
        let excess_acked = self
            .ack_agg
            .update(now, acked, self.round_count, self.max_bw.get());
        if is_round_start {
            self.check_full_bw_reached(app_limited);
        }
        self.advance_mode(now, in_flight, is_round_start);
        self.update_cwnd(acked, in_flight, excess_acked, is_round_start);

        self.batch_lost_bytes = 0;
        self.batch_ecn_ce = false;
        if in_flight == 0 {
            self.idle_since_last_ack = true;
        }
    }

    fn on_congestion_event(
        &mut self,
        _now: Instant,
        _sent: Instant,
        is_persistent_congestion: bool,
        lost_bytes: u64,
    ) {
        if is_persistent_congestion {
            self.cwnd = self.min_cwnd;
            self.recovery_state = RecoveryState::NotInRecovery;
            self.batch_lost_bytes = 0;
            self.batch_ecn_ce = false;
            return;
        }
        if lost_bytes == 0 {
            // `quinn-proto` signals ECN CE marks via `on_congestion_event(..., false, 0)`.
            self.batch_ecn_ce = true;
        } else {
            self.batch_lost_bytes = self.batch_lost_bytes.saturating_add(lost_bytes);
        }
    }

    fn on_mtu_update(&mut self, new_mtu: u16) {
        self.current_mtu = u64::from(new_mtu).max(BASE_DATAGRAM_SIZE);
        self.min_cwnd = MIN_CWND_PACKETS * self.current_mtu;
        self.init_cwnd = self.config.initial_window.max(self.min_cwnd);
        self.cwnd = self.cwnd.max(self.min_cwnd);
    }

    fn window(&self) -> u64 {
        if self.mode == Mode::ProbeRtt {
            return self.probe_rtt_cwnd();
        }
        if self.recovery_state != RecoveryState::NotInRecovery && self.mode != Mode::Startup {
            return self.cwnd.min(self.recovery_window);
        }
        self.cwnd
    }

    fn metrics(&self) -> ControllerMetrics {
        let mut m = ControllerMetrics::default();
        m.congestion_window = self.window();
        m.pacing_rate = Some(self.max_bw.get().saturating_mul(8));
        m
    }

    fn clone_box(&self) -> Box<dyn Controller> {
        Box::new(self.clone())
    }

    fn initial_window(&self) -> u64 {
        self.init_cwnd
    }

    fn into_any(self: Box<Self>) -> Box<dyn Any> {
        self
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{IpAddr, Ipv4Addr, SocketAddr};
    use std::sync::Mutex;
    use wtransport::tls::Sha256Digest;
    use wtransport::{ClientConfig, Endpoint, Identity, ServerConfig};

    /// Obtains a genuine `quinn_proto::RttEstimator` from a fast loopback QUIC handshake
    /// (so `rtt.min()` is small and monotonically non-increasing, exercising the real trait path).
    async fn capture_real_rtt_estimator() -> RttEstimator {
        struct SpyFactory {
            captured: Arc<Mutex<Option<RttEstimator>>>,
        }
        struct SpyController {
            inner: Box<dyn Controller>,
            captured: Arc<Mutex<Option<RttEstimator>>>,
        }
        impl ControllerFactory for SpyFactory {
            fn build(self: Arc<Self>, now: Instant, current_mtu: u16) -> Box<dyn Controller> {
                let inner = Arc::new(TesmapsBbrConfig::default()).build(now, current_mtu);
                Box::new(SpyController {
                    inner,
                    captured: Arc::clone(&self.captured),
                })
            }
        }
        impl Controller for SpyController {
            fn on_sent(&mut self, now: Instant, bytes: u64, pn: u64) {
                self.inner.on_sent(now, bytes, pn);
            }
            fn on_ack(
                &mut self,
                now: Instant,
                sent: Instant,
                bytes: u64,
                app_limited: bool,
                rtt: &RttEstimator,
            ) {
                let mut g = self.captured.lock().unwrap();
                *g = Some(*rtt);
                self.inner.on_ack(now, sent, bytes, app_limited, rtt);
            }
            fn on_end_acks(
                &mut self,
                now: Instant,
                in_flight: u64,
                app_limited: bool,
                largest: Option<u64>,
            ) {
                self.inner
                    .on_end_acks(now, in_flight, app_limited, largest);
            }
            fn on_congestion_event(
                &mut self,
                now: Instant,
                sent: Instant,
                persistent: bool,
                lost: u64,
            ) {
                self.inner
                    .on_congestion_event(now, sent, persistent, lost);
            }
            fn on_mtu_update(&mut self, new_mtu: u16) {
                self.inner.on_mtu_update(new_mtu);
            }
            fn window(&self) -> u64 {
                self.inner.window()
            }
            fn clone_box(&self) -> Box<dyn Controller> {
                Box::new(SpyController {
                    inner: self.inner.clone_box(),
                    captured: Arc::clone(&self.captured),
                })
            }
            fn initial_window(&self) -> u64 {
                self.inner.initial_window()
            }
            fn into_any(self: Box<Self>) -> Box<dyn Any> {
                self
            }
        }

        let captured = Arc::new(Mutex::new(None));
        let cert = tesmaps_cert::generate_cert(
            "TESMAPS1",
            tesmaps_cert::current_epoch(),
            Ipv4Addr::LOCALHOST,
        )
        .unwrap();
        let identity = Identity::new(
            wtransport::tls::CertificateChain::single(
                wtransport::tls::Certificate::from_der(cert.cert_der.clone()).unwrap(),
            ),
            wtransport::tls::PrivateKey::from_der_pkcs8(cert.pkcs8_key_der.clone()),
        );
        let mut transport = wtransport::quinn::TransportConfig::default();
        transport.congestion_controller_factory(Arc::new(SpyFactory {
            captured: Arc::clone(&captured),
        }));
        let server_cfg = ServerConfig::builder()
            .with_bind_address(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0))
            .with_custom_transport(identity, transport)
            .build();
        let server_ep = Endpoint::server(server_cfg).unwrap();
        let port = server_ep.local_addr().unwrap().port();

        let accept_task = tokio::spawn(async move {
            let incoming = server_ep.accept().await;
            let req = incoming.await.unwrap();
            let conn = req.accept().await.unwrap();
            let mut uni = conn.open_uni().await.unwrap().await.unwrap();
            uni.write_all(b"probe-rtt-capture").await.unwrap();
            let _ = uni.finish().await;
            conn
        });

        let client_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes([Sha256Digest::new(cert.sha256_hash)])
            .build();
        let client_ep = Endpoint::client(client_cfg).unwrap();
        let client_conn = client_ep
            .connect(format!("https://127.0.0.1:{port}/wt"))
            .await
            .unwrap();
        let mut recv = client_conn.accept_uni().await.unwrap();
        let mut buf = [0u8; 32];
        let _ = recv.read(&mut buf).await;
        let server_conn = accept_task.await.unwrap();

        // Wait briefly for final ACK to populate `captured`.
        let mut result = None;
        for _ in 0..50 {
            if let Some(rtt) = *captured.lock().unwrap() {
                result = Some(rtt);
                break;
            }
            tokio::time::sleep(Duration::from_millis(2)).await;
        }
        client_conn.close(wtransport::VarInt::from_u32(0), b"done");
        server_conn.close(wtransport::VarInt::from_u32(0), b"done");
        result.expect("handshake must produce RttEstimator sample")
    }

    #[test]
    fn startup_does_not_stall_in_probe_rtt_on_first_ack() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(5);

        bbr.on_sent(t0, 24_000, 20);
        let t1 = t0 + rtt;
        for _ in 0..20 {
            bbr.record_ack_packet(t1, t0, 1200, rtt);
        }
        bbr.on_end_acks(t1, 12_000, false, Some(20));

        assert_ne!(bbr.mode, Mode::ProbeRtt, "must not enter ProbeRtt at t=0");
        assert!(
            bbr.window() >= bbr.initial_window(),
            "startup cwnd must not collapse on first ACK (got {})",
            bbr.window()
        );
    }

    #[test]
    fn batched_acks_estimate_full_aggregate_bandwidth() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(2);

        // 20 packets (24,000 bytes) ACKed in a single batch after 2ms => 12 MB/s (96 Mbps).
        let t1 = t0 + rtt;
        bbr.on_sent(t0, 24_000, 20);
        for _ in 0..20 {
            bbr.record_ack_packet(t1, t0, 1200, rtt);
        }
        bbr.on_end_acks(t1, 12_000, false, Some(20));

        let est_bytes_per_sec = bbr.max_bw.get();
        assert!(
            est_bytes_per_sec >= 10_000_000,
            "expected >=10 MB/s from 20-pkt batch, got {est_bytes_per_sec} B/s"
        );
    }

    #[tokio::test]
    async fn controller_on_ack_triggers_probe_rtt_and_adapts_min_rtt_upward() {
        // Real RttEstimator from loopback has tiny monotonic `rtt.min()` (<5ms).
        let frozen_rtt = capture_real_rtt_estimator().await;
        assert!(
            frozen_rtt.min() < Duration::from_millis(10),
            "expected fast loopback rtt.min(), got {:?}",
            frozen_rtt.min()
        );

        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);

        // Initial fast phase at 2ms RTT.
        let fast_rtt = Duration::from_millis(2);
        bbr.on_sent(t0, 12_000, 10);
        let t1 = t0 + fast_rtt;
        for _ in 0..10 {
            <TesmapsBbr as Controller>::on_ack(&mut bbr, t1, t0, 1200, false, &frozen_rtt);
        }
        bbr.on_end_acks(t1, 12_000, false, Some(10));
        assert_eq!(bbr.min_rtt, Some(fast_rtt));
        assert_ne!(bbr.mode, Mode::ProbeRtt);

        // Path RTT permanently rises to 15ms while `frozen_rtt.min()` stays tiny (<2ms).
        // Calling actual `Controller::on_ack` for >10s must NOT reset `min_rtt_stamp`.
        let high_rtt = Duration::from_millis(15);
        let mut now = t1;
        let mut pn = 10u64;
        let mut entered_probe_rtt = false;
        for _ in 0..15 {
            now += Duration::from_secs(1);
            let sent = now - high_rtt;
            pn += 10;
            bbr.on_sent(sent, 12_000, pn);
            for _ in 0..10 {
                <TesmapsBbr as Controller>::on_ack(&mut bbr, now, sent, 1200, false, &frozen_rtt);
            }
            bbr.on_end_acks(now, 12_000, false, Some(pn));
            if bbr.mode == Mode::ProbeRtt {
                entered_probe_rtt = true;
                break;
            }
        }
        assert!(
            entered_probe_rtt,
            "ProbeRtt must trigger after 10s when actual RTT rises above min_rtt despite frozen RttEstimator::min()"
        );

        // Drain in_flight to start the 200ms ProbeRtt timer, then observe 15ms RTT until exit.
        now += high_rtt;
        pn += 4;
        let sent_drain = now - high_rtt;
        bbr.on_sent(sent_drain, 4800, pn);
        <TesmapsBbr as Controller>::on_ack(&mut bbr, now, sent_drain, 1200, false, &frozen_rtt);
        bbr.on_end_acks(now, 1200, false, Some(pn));
        assert_eq!(bbr.mode, Mode::ProbeRtt);

        now += Duration::from_millis(220);
        pn += 4;
        let sent_exit = now - high_rtt;
        bbr.on_sent(sent_exit, 4800, pn);
        <TesmapsBbr as Controller>::on_ack(&mut bbr, now, sent_exit, 1200, false, &frozen_rtt);
        bbr.on_end_acks(now, 1200, false, Some(pn));

        assert_ne!(bbr.mode, Mode::ProbeRtt, "must exit ProbeRtt after 200ms");
        assert_eq!(
            bbr.min_rtt,
            Some(high_rtt),
            "min_rtt must adapt upward to 15ms after ProbeRtt (got {:?})",
            bbr.min_rtt
        );
    }

    #[test]
    fn wifi_ampdu_burst_after_window_reset_does_not_inflate_bandwidth() {
        // Counterexample 1: 15ms Wi-Fi RTT, true link capacity = 20 Mbps (2.5 MB/s = 37.5 KB / 15ms).
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(15);
        let true_bw_bps: u64 = 2_500_000; // 20 Mbps

        // Warm up two 15ms rounds at true 20 Mbps (37.5 KB per 15ms => ~31 packets).
        let mut now = t0;
        let mut pn = 0u64;
        for _ in 0..3 {
            let sent = now;
            pn += 31;
            bbr.on_sent(sent, 31 * 1200, pn);
            now += rtt;
            for _ in 0..31 {
                bbr.record_ack_packet(now, sent, 1200, rtt);
            }
            bbr.on_end_acks(now, 31 * 1200, false, Some(pn));
        }

        // Just 150us after window reset, a 10-packet A-MPDU burst (12 KB) advances the round.
        // Previously this divided 12KB / 150us = 80 MB/s (640 Mbps, 32x spike!).
        let burst_sent = now - rtt + Duration::from_micros(150);
        pn += 10;
        bbr.on_sent(now, 10 * 1200, pn);
        now += Duration::from_micros(150);
        for _ in 0..10 {
            bbr.record_ack_packet(now, burst_sent, 1200, rtt);
        }
        bbr.on_end_acks(now, 25 * 1200, false, Some(pn));

        // Finish the rest of the 15ms round (21 more packets at true 20 Mbps).
        let rest_sent = now;
        now += rtt - Duration::from_micros(150);
        pn += 21;
        bbr.on_sent(rest_sent, 21 * 1200, pn);
        for _ in 0..21 {
            bbr.record_ack_packet(now, rest_sent, 1200, rtt);
        }
        bbr.on_end_acks(now, 31 * 1200, false, Some(pn));

        let est_bw = bbr.max_bw.get();
        assert!(
            est_bw <= true_bw_bps * 2,
            "150us A-MPDU burst inflated BW >2x true 20 Mbps: got {} Mbps",
            (est_bw * 8) / 1_000_000
        );
    }

    #[test]
    fn still_map_500ms_pause_followed_by_idr_burst_does_not_collapse_bandwidth() {
        // Counterexample 2: 15ms Wi-Fi RTT, 20 Mbps link, 500ms static-map pause, then 80 KB IDR.
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(15);

        // Initial steady 20 Mbps rounds, then pipe drains to in_flight == 0 (static screen).
        let mut now = t0;
        let mut pn = 0u64;
        for round in 0..4 {
            let sent = now;
            pn += 31;
            bbr.on_sent(sent, 31 * 1200, pn);
            now += rtt;
            for _ in 0..31 {
                bbr.record_ack_packet(now, sent, 1200, rtt);
            }
            let in_flight = if round == 3 { 0 } else { 31 * 1200 };
            bbr.on_end_acks(now, in_flight, false, Some(pn));
        }
        let bw_before_pause = bbr.max_bw.get();
        assert!(bw_before_pause >= 2_000_000);

        // 500ms static map pause (no packets sent).
        now += Duration::from_millis(500);

        // 80 KB IDR arrives and blasts out, filling cwnd (`app_limited = false`).
        let idr_sent = now;
        pn += 66;
        bbr.on_sent(idr_sent, 66 * 1200, pn);

        // 15ms later, first 24 KB (20 pkts) of the IDR is ACKed.
        now += rtt;
        for _ in 0..20 {
            bbr.record_ack_packet(now, idr_sent, 1200, rtt);
        }
        bbr.on_end_acks(now, 46 * 1200, false, Some(pn - 46));

        // Deliver next 10 rounds at 20 Mbps so the old pre-pause BW expires from the 10-round max filter.
        for _ in 0..11 {
            let sent = now;
            pn += 31;
            bbr.on_sent(sent, 31 * 1200, pn);
            now += rtt;
            for _ in 0..31 {
                bbr.record_ack_packet(now, sent, 1200, rtt);
            }
            bbr.on_end_acks(now, 31 * 1200, false, Some(pn));
        }

        // BW must stay near 12-20 Mbps (never collapsed to 0.37 Mbps / 700 B BDP!).
        let est_bw = bbr.max_bw.get();
        assert!(
            est_bw >= 1_500_000,
            "500ms pause collapsed estimated BW to {} B/s ({} Mbps)",
            est_bw,
            (est_bw * 8) as f64 / 1_000_000.0
        );
        assert!(
            bbr.window() >= 40_000,
            "cwnd collapsed after 500ms pause: {}",
            bbr.window()
        );
    }

    #[test]
    fn continuous_ten_percent_ampdu_loss_does_not_collapse_cwnd() {
        // P1 #3: 10% packet loss across 32-pkt A-MPDU batches at 15ms RTT over 30 rounds
        // must NOT decay cwnd to 4*MTU and must sustain >15 Mbps (>28.1 KB/round).
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(15);

        let mut now = t0;
        let mut pn = 0u64;

        // Establish 20 Mbps baseline over 5 clean rounds so BBR exits Startup into ProbeBw.
        for _ in 0..5 {
            let sent = now;
            pn += 32;
            bbr.on_sent(sent, 32 * 1200, pn);
            now += rtt;
            for _ in 0..32 {
                bbr.record_ack_packet(now, sent, 1200, rtt);
            }
            bbr.on_end_acks(now, 32 * 1200, false, Some(pn));
        }

        // Now run 30 consecutive rounds with 10% packet loss (~3 of 32 packets lost EVERY round).
        let min_cwnd_for_15_mbps = (15_000_000u64 / 8) * 15 / 1000; // 28,125 bytes per 15ms RTT
        for round in 0..30 {
            let sent = now;
            let cwnd_before = bbr.window();
            let pkts_to_send = (cwnd_before / 1200).clamp(1, 32);
            let lost_pkts = (pkts_to_send / 10).max(1);
            let acked_pkts = pkts_to_send.saturating_sub(lost_pkts);
            let in_flight = pkts_to_send * 1200;

            pn += pkts_to_send;
            bbr.on_sent(sent, in_flight, pn);

            now += rtt;
            bbr.on_congestion_event(now, sent, false, lost_pkts * 1200);
            for _ in 0..acked_pkts {
                bbr.record_ack_packet(now, sent, 1200, rtt);
            }
            // Remaining in-flight equals next burst in flight (~acked_pkts * 1200).
            bbr.on_end_acks(now, acked_pkts * 1200, false, Some(pn));

            assert!(
                bbr.window() > MIN_CWND_PACKETS * 1200,
                "cwnd collapsed to 4*MTU on lossy round {round}: {}",
                bbr.window()
            );
            assert!(
                bbr.window() >= min_cwnd_for_15_mbps,
                "cwnd dropped below 15 Mbps budget on round {round}: {} < {min_cwnd_for_15_mbps}",
                bbr.window()
            );
        }
    }

    #[test]
    fn ecn_ce_triggers_mild_bounded_reduction_without_collapsing_cwnd() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(5);

        let mut now = t0;
        let mut pn = 0u64;
        for _ in 0..6 {
            let sent = now;
            pn += 60;
            bbr.on_sent(sent, 60 * 1200, pn);
            now += rtt;
            for _ in 0..60 {
                bbr.record_ack_packet(now, sent, 1200, rtt);
            }
            bbr.on_end_acks(now, 60 * 1200, false, Some(pn));
        }
        let before = bbr.window();

        // ECN CE event (`lost_bytes == 0`, `is_persistent_congestion == false`).
        let sent = now;
        pn += 60;
        bbr.on_sent(sent, 60 * 1200, pn);
        now += rtt;
        bbr.on_congestion_event(now, sent, false, 0);
        for _ in 0..60 {
            bbr.record_ack_packet(now, sent, 1200, rtt);
        }
        bbr.on_end_acks(now, 60 * 1200, false, Some(pn));

        let after = bbr.window();
        assert!(
            after < before,
            "ECN CE should apply a mild reduction: before={before}, after={after}"
        );
        assert!(
            after >= before * 75 / 100,
            "ECN CE reduction must be bounded (~15%), not a collapse: before={before}, after={after}"
        );
    }

    #[test]
    fn ack_aggregation_headroom_prevents_wifi_burst_starvation_while_bounding_bloat() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1452);
        let rtt = Duration::from_micros(100);

        let mut now = t0;
        let mut pn = 0u64;
        for _ in 0..10 {
            let sent = now;
            pn += 45;
            bbr.on_sent(sent, 45 * 1452, pn);
            now += Duration::from_micros(300);
            for _ in 0..45 {
                bbr.record_ack_packet(now, sent, 1452, rtt);
            }
            bbr.on_end_acks(now, 65_340, false, Some(pn));
        }

        let cwnd = bbr.window();
        assert!(
            (64 * 1024..=512 * 1024).contains(&cwnd),
            "expected bounded burst-aware cwnd in [64KB, 512KB], got {cwnd}"
        );
    }

    #[test]
    fn transient_loss_does_not_halve_cwnd_and_persistent_congestion_clamps_to_min() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(5);

        let mut now = t0;
        let mut pn = 0u64;
        for _ in 0..8 {
            let sent = now;
            pn += 80;
            bbr.on_sent(sent, 80 * 1200, pn);
            now += rtt;
            for _ in 0..80 {
                bbr.record_ack_packet(now, sent, 1200, rtt);
            }
            bbr.on_end_acks(now, 96_000, false, Some(pn));
        }
        let steady_cwnd = bbr.window();
        assert!(steady_cwnd >= 100_000, "steady cwnd={steady_cwnd}");

        // Single lost packet (1200 B) must NOT slash cwnd in half like CUBIC.
        let sent = now;
        pn += 40;
        bbr.on_sent(sent, 40 * 1200, pn);
        now += rtt;
        bbr.on_congestion_event(now, sent, false, 1200);
        for _ in 0..39 {
            bbr.record_ack_packet(now, sent, 1200, rtt);
        }
        bbr.on_end_acks(now, 90_000, false, Some(pn));
        assert!(
            bbr.window() > steady_cwnd * 6 / 10,
            "transient single-packet loss collapsed cwnd: {steady_cwnd} -> {}",
            bbr.window()
        );

        // Persistent congestion must safely collapse to min_cwnd.
        bbr.on_congestion_event(now, sent, true, 12_000);
        assert_eq!(bbr.window(), MIN_CWND_PACKETS * 1200);
    }

    #[test]
    fn app_limited_1080p60_hotspot_video_never_starves_cwnd_or_stalls_in_probe_rtt() {
        // Real Pixel 9 Pro XL 2.4 GHz hotspot scenario: 13.4 Mbps (~28 KB P-frames every 16.7 ms)
        // drains to `in_flight == 0` between frames, so `max_bw` measures the app bitrate (~1.7 MB/s)
        // instead of Wi-Fi link capacity. BBR must keep cwnd >= 96 KiB (single-RTT frame + keyframe
        // burst) and adapt `min_rtt` upward across 10s expiry without stalling in 200ms ProbeRtt.
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);

        let mut now = t0;
        let mut pn = 0u64;
        // Initial fast frame at 4ms RTT.
        pn += 24;
        bbr.on_sent(now, 24 * 1200, pn);
        now += Duration::from_millis(4);
        for _ in 0..24 {
            bbr.record_ack_packet(now, t0, 1200, Duration::from_millis(4));
        }
        bbr.on_end_acks(now, 0, true, Some(pn));
        assert_eq!(bbr.min_rtt, Some(Duration::from_millis(4)));

        // Stream 12 seconds (720 frames at 60 fps) with path RTT elevated to 12ms and in_flight
        // draining to 0 after each 28 KB frame (`app_limited = true`).
        let steady_rtt = Duration::from_millis(12);
        for frame in 0..720u64 {
            let sent = t0 + Duration::from_micros((frame + 1) * 16_667);
            let pkts = if frame % 60 == 0 { 64 } else { 24 };
            pn += pkts;
            bbr.on_sent(sent, pkts * 1200, pn);
            now = sent + steady_rtt;
            for _ in 0..pkts {
                bbr.record_ack_packet(now, sent, 1200, steady_rtt);
            }
            bbr.on_end_acks(now, 0, true, Some(pn));

            assert_ne!(
                bbr.mode,
                Mode::ProbeRtt,
                "app-limited video must not stall in ProbeRtt at frame {frame}"
            );
            assert!(
                bbr.window() >= VIDEO_BURST_FLOOR_CWND,
                "app-limited cwnd starved below 96 KiB frame burst at frame {frame}: {}",
                bbr.window()
            );
        }

        // After 10s expiry, min_rtt must have refreshed upward to the unloaded 12ms sample.
        assert_eq!(
            bbr.min_rtt,
            Some(steady_rtt),
            "expected unloaded min_rtt refresh to 12ms, got {:?}",
            bbr.min_rtt
        );
    }
}
