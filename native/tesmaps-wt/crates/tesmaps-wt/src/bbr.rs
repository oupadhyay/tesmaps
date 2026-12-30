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
//! - Aggregate per-RTT delivery-rate estimation (immune to batched-ACK `delta == 0`),
//! - Proper 10 s `min_rtt` expiration anchored at connection creation (zero startup ProbeRtt stall),
//! - Bounded Google-BBR ACK-aggregation (`max_extra_acked`) headroom so 802.11 A-MPDU Wi-Fi bursts
//!   and host GSO/batching never starve the pipeline while preventing megabyte CUBIC bufferbloat,
//! - Loss-resilient recovery that does not halve `cwnd` on transient cabin Wi-Fi packet loss.

use quinn_proto::RttEstimator;
use std::any::Any;
use std::sync::Arc;
use std::time::{Duration, Instant};
use wtransport::quinn::congestion::{Controller, ControllerFactory, ControllerMetrics};

const BASE_DATAGRAM_SIZE: u64 = 1200;
/// 64 packets (~76-92 KiB): launches an initial 1080p keyframe smoothly without router bloat.
const DEFAULT_INITIAL_WINDOW_PACKETS: u64 = 64;
const MIN_CWND_PACKETS: u64 = 4;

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
/// Minimum bandwidth sampling interval so sub-50us clock jitter cannot skew rate estimates.
const MIN_BW_SAMPLE_INTERVAL: Duration = Duration::from_micros(100);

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
            // A single large ACK batch itself represents burst aggregation.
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
}

#[derive(Debug, Clone)]
pub struct TesmapsBbr {
    config: Arc<TesmapsBbrConfig>,
    current_mtu: u64,
    min_cwnd: u64,
    init_cwnd: u64,
    cwnd: u64,
    mode: Mode,

    // Delivery rate / bandwidth estimation across full rounds / non-zero ACK intervals.
    delivered_bytes: u64,
    batch_acked_bytes: u64,
    sample_start_delivered: u64,
    sample_start_time: Instant,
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

    // min_rtt & ProbeRtt state (timer anchored to connection creation, NOT None).
    min_rtt: Option<Duration>,
    min_rtt_stamp: Instant,
    probe_rtt_done_stamp: Option<Instant>,

    // Brief loss conservation state (protects against burst loss without CUBIC 50% halving).
    in_recovery: bool,
    recovery_end_pn: u64,
    recovery_window: u64,
    batch_lost_bytes: u64,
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
            sample_start_delivered: 0,
            sample_start_time: now,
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
            probe_rtt_done_stamp: None,
            in_recovery: false,
            recovery_end_pn: 0,
            recovery_window: init_cwnd,
            batch_lost_bytes: 0,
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
        let bdp = self.bdp();
        if bdp == 0 {
            return self.init_cwnd;
        }
        let quantum = 3 * self.current_mtu;
        let scaled = (bdp as f64 * gain) as u64;
        scaled
            .saturating_add(extra_acked)
            .saturating_add(quantum)
            .max(self.min_cwnd)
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

    fn update_bandwidth(&mut self, now: Instant, is_round_start: bool, app_limited: bool) {
        let elapsed = now.saturating_duration_since(self.sample_start_time);
        let min_window = self
            .min_rtt
            .unwrap_or(MIN_BW_SAMPLE_INTERVAL)
            .max(MIN_BW_SAMPLE_INTERVAL);

        // Compute delivery rate once at least a full RTT (or >= 100us) has elapsed,
        // aggregating EVERY byte ACKed across all batches in that interval.
        if (is_round_start && elapsed >= MIN_BW_SAMPLE_INTERVAL) || elapsed >= min_window {
            let delta_bytes = self.delivered_bytes.saturating_sub(self.sample_start_delivered);
            if delta_bytes > 0 && elapsed.as_nanos() > 0 {
                let bw_bps = ((u128::from(delta_bytes) * 1_000_000_000u128) / elapsed.as_nanos())
                    as u64;
                if !app_limited || bw_bps >= self.max_bw.get() {
                    self.max_bw.update(self.round_count, bw_bps);
                }
            }
            self.sample_start_delivered = self.delivered_bytes;
            self.sample_start_time = now;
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

        // Enter ProbeRtt only after MIN_RTT_EXPIRY (10s) without a fresh min_rtt sample.
        if self.mode != Mode::ProbeRtt
            && self.min_rtt.is_some()
            && now.saturating_duration_since(self.min_rtt_stamp) >= MIN_RTT_EXPIRY
        {
            self.mode = Mode::ProbeRtt;
            self.probe_rtt_done_stamp = None;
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

    fn update_cwnd(&mut self, acked: u64, in_flight: u64, excess_acked: u64) {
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

        self.cwnd = self.cwnd.max(self.min_cwnd);

        // Manage brief packet-loss conservation window (at most 1 round trip, never halves BDP).
        if self.batch_lost_bytes > 0 {
            if !self.in_recovery {
                self.in_recovery = true;
                self.recovery_end_pn = self.max_sent_pn;
                self.recovery_window = self
                    .cwnd
                    .saturating_sub(self.batch_lost_bytes)
                    .max(in_flight.saturating_add(acked))
                    .max(self.min_cwnd);
            } else {
                self.recovery_end_pn = self.max_sent_pn;
                self.recovery_window = self
                    .recovery_window
                    .saturating_sub(self.batch_lost_bytes)
                    .max(self.min_cwnd);
            }
        } else if self.in_recovery {
            if self.max_acked_pn > self.recovery_end_pn {
                self.in_recovery = false;
            } else {
                self.recovery_window = self
                    .recovery_window
                    .saturating_add(acked)
                    .max(in_flight.saturating_add(acked))
                    .max(self.min_cwnd);
            }
        }
    }

    fn on_ack_sample(&mut self, now: Instant, bytes: u64, sample_min_rtt: Duration) {
        self.batch_acked_bytes = self.batch_acked_bytes.saturating_add(bytes);
        if !sample_min_rtt.is_zero() {
            match self.min_rtt {
                None => {
                    self.min_rtt = Some(sample_min_rtt);
                    self.min_rtt_stamp = now;
                }
                Some(cur) if sample_min_rtt <= cur => {
                    self.min_rtt = Some(sample_min_rtt);
                    self.min_rtt_stamp = now;
                }
                Some(_) => {}
            }
        }
    }
}

impl Controller for TesmapsBbr {
    fn on_sent(&mut self, _now: Instant, _bytes: u64, last_packet_number: u64) {
        self.max_sent_pn = last_packet_number;
    }

    fn on_ack(
        &mut self,
        now: Instant,
        _sent: Instant,
        bytes: u64,
        _app_limited: bool,
        rtt: &RttEstimator,
    ) {
        self.on_ack_sample(now, bytes, rtt.min());
    }

    fn on_end_acks(
        &mut self,
        now: Instant,
        in_flight: u64,
        app_limited: bool,
        largest_packet_num_acked: Option<u64>,
    ) {
        let acked = std::mem::take(&mut self.batch_acked_bytes);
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

        self.update_bandwidth(now, is_round_start, app_limited);
        let excess_acked = self
            .ack_agg
            .update(now, acked, self.round_count, self.max_bw.get());
        if is_round_start {
            self.check_full_bw_reached(app_limited);
        }
        self.advance_mode(now, in_flight, is_round_start);
        self.update_cwnd(acked, in_flight, excess_acked);
        self.batch_lost_bytes = 0;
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
            self.in_recovery = false;
            self.batch_lost_bytes = 0;
            return;
        }
        self.batch_lost_bytes = self.batch_lost_bytes.saturating_add(lost_bytes);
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
        if self.in_recovery && self.mode != Mode::Startup {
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

    #[test]
    fn startup_does_not_stall_in_probe_rtt_on_first_ack() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt = Duration::from_millis(5);

        bbr.on_sent(t0, 24_000, 20);
        let t1 = t0 + Duration::from_millis(5);
        for _ in 0..20 {
            bbr.on_ack_sample(t1, 1200, rtt);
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
        let t1 = t0 + Duration::from_millis(2);
        bbr.on_sent(t0, 24_000, 20);
        for _ in 0..20 {
            bbr.on_ack_sample(t1, 1200, rtt);
        }
        bbr.on_end_acks(t1, 12_000, false, Some(20));

        let est_bytes_per_sec = bbr.max_bw.get();
        assert!(
            est_bytes_per_sec >= 10_000_000,
            "expected >=10 MB/s from 20-pkt batch, got {est_bytes_per_sec} B/s"
        );
    }

    #[test]
    fn ack_aggregation_headroom_prevents_wifi_burst_starvation_while_bounding_bloat() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1452);
        // Tiny empty-link min_rtt (100us) with 64KB aggregated ACK bursts.
        let rtt = Duration::from_micros(100);

        let mut now = t0;
        let mut pn = 0u64;
        for _ in 0..10 {
            pn += 45;
            bbr.on_sent(now, 45 * 1452, pn);
            now += Duration::from_micros(300);
            for _ in 0..45 {
                bbr.on_ack_sample(now, 1452, rtt);
            }
            bbr.on_end_acks(now, 65_340, false, Some(pn));
        }

        // Must preserve >=64KB burst headroom (does not starve on 100us min_rtt BDP ~20KB),
        // yet stay tightly bounded well below CUBIC's 1.25MB bufferbloat!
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

        // Drive steady 20 MB/s over 5ms RTT (BDP = 100 KB, cwnd ~ 200+ KB).
        let mut now = t0;
        let mut pn = 0u64;
        for _ in 0..8 {
            pn += 80;
            bbr.on_sent(now, 80 * 1200, pn);
            now += Duration::from_millis(5);
            for _ in 0..80 {
                bbr.on_ack_sample(now, 1200, rtt);
            }
            bbr.on_end_acks(now, 96_000, false, Some(pn));
        }
        let steady_cwnd = bbr.window();
        assert!(steady_cwnd >= 100_000, "steady cwnd={steady_cwnd}");

        // Single lost packet (1200 B) must NOT slash cwnd in half like CUBIC.
        bbr.on_congestion_event(now, now - Duration::from_millis(5), false, 1200);
        pn += 40;
        bbr.on_sent(now, 40 * 1200, pn);
        now += Duration::from_millis(5);
        for _ in 0..39 {
            bbr.on_ack_sample(now, 1200, rtt);
        }
        bbr.on_end_acks(now, 90_000, false, Some(pn));
        assert!(
            bbr.window() > steady_cwnd * 6 / 10,
            "transient single-packet loss collapsed cwnd: {steady_cwnd} -> {}",
            bbr.window()
        );

        // Persistent congestion must safely collapse to min_cwnd.
        bbr.on_congestion_event(now, now - Duration::from_millis(5), true, 12_000);
        assert_eq!(bbr.window(), MIN_CWND_PACKETS * 1200);
    }

    #[test]
    fn probe_rtt_triggers_after_ten_seconds_and_exits_after_200ms() {
        let t0 = Instant::now();
        let cfg = Arc::new(TesmapsBbrConfig::default());
        let mut bbr = TesmapsBbr::new(cfg, t0, 1200);
        let rtt_low = Duration::from_millis(2);
        let rtt_high = Duration::from_millis(5);

        bbr.on_sent(t0, 12_000, 10);
        let t1 = t0 + Duration::from_millis(2);
        for _ in 0..10 {
            bbr.on_ack_sample(t1, 1200, rtt_low);
        }
        bbr.on_end_acks(t1, 12_000, false, Some(10));
        assert_ne!(bbr.mode, Mode::ProbeRtt);

        // 11s later with higher RTT -> enters ProbeRtt.
        let t2 = t1 + Duration::from_secs(11);
        bbr.on_sent(t2, 12_000, 20);
        bbr.on_ack_sample(t2, 1200, rtt_high);
        bbr.on_end_acks(t2, 1200, false, Some(20));
        assert_eq!(bbr.mode, Mode::ProbeRtt);

        // First call with low in_flight schedules probe_rtt_done_stamp = t3 + 200ms.
        let t3 = t2 + Duration::from_millis(10);
        bbr.on_sent(t3, 1200, 25);
        bbr.on_ack_sample(t3, 1200, rtt_high);
        bbr.on_end_acks(t3, 1200, false, Some(25));
        assert_eq!(bbr.mode, Mode::ProbeRtt);

        // After 200ms and a round start -> exits ProbeRtt cleanly.
        let t4 = t3 + Duration::from_millis(210);
        bbr.on_sent(t4, 1200, 30);
        bbr.on_ack_sample(t4, 1200, rtt_high);
        bbr.on_end_acks(t4, 1200, false, Some(30));
        assert_ne!(bbr.mode, Mode::ProbeRtt);
    }
}
