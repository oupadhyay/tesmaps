//! WebTransport (HTTP/3 + QUIC) server for tesmaps with selectable congestion control
//! (`Cubic`, `Bbr`, `Hotspot`), flag-gated video queue capacity (`60` vs `180`) and datagram
//! touch reception, zero-copy pooled video streaming, and exact-once delivery callbacks.

use crate::bbr::TesmapsBbrConfig;
use crate::link::{LinkState, PROBE};
use crate::video::send_video;
use crate::video_queue::{VideoQueue, LONG_VIDEO_QUEUE_CAPACITY, SHORT_VIDEO_QUEUE_CAPACITY};
use crate::wire::{
    is_heartbeat_datagram, is_valid_touch_datagram, write_control_frame_with_buf,
    ControlFrameReader, MSG_TYPE_AUDIO_PCM, MSG_TYPE_CONTROL_JSON, MSG_TYPE_TOUCH_BINARY,
};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;
use tesmaps_cert::{current_epoch, generate_cert, CertError, GeneratedCert};
use thiserror::Error;
use tokio::runtime::{Builder as RuntimeBuilder, Handle as RuntimeHandle, Runtime};
use tokio::sync::{mpsc, oneshot, watch};
use wtransport::endpoint::endpoint_side;
use wtransport::quinn;
use wtransport::{Connection, Endpoint, Identity, ServerConfig, VarInt};

pub const THREAD_NAME: &str = "tesmaps-wt";
const CONTROL_CHANNEL_CAP: usize = 64;
const AUDIO_CHANNEL_CAP: usize = 32;
/// Each rollover timer wakeup burns idle power on Android; the deterministic certificate changes
/// every 13 days, and incoming connections also check the current epoch on accept.
const DEFAULT_ROLLOVER_CHECK_INTERVAL: Duration = Duration::from_secs(600);

/// QUIC initial RTT estimate for `CongestionMode::Bbr` on cabin Wi-Fi.
const QUIC_BBR_INITIAL_RTT: Duration = Duration::from_millis(15);
const QUIC_IDLE_TIMEOUT: Duration = Duration::from_secs(20);
const QUIC_KEEP_ALIVE_INTERVAL: Duration = Duration::from_secs(5);
const QUIC_BBR_SEND_WINDOW_BYTES: u64 = 2 * 1024 * 1024;
const QUIC_BBR_STREAM_RECV_WINDOW_BYTES: u32 = 256 * 1024;
const QUIC_BBR_CONN_RECV_WINDOW_BYTES: u32 = 1024 * 1024;
const QUIC_BBR_DATAGRAM_BUFFER_BYTES: usize = 64 * 1024;

/// Preferred UDP socket send buffer sizes for `CongestionMode::Bbr` (fallback on OS caps).
const UDP_SND_BUF_CANDIDATES: [usize; 3] = [1024 * 1024, 512 * 1024, 256 * 1024];
const UDP_RCV_BUF_BYTES: usize = 256 * 1024;

#[derive(Debug, Error)]
pub enum ServerError {
    #[error("invalid bind IP '{0}'")]
    InvalidBindIp(String),
    #[error("invalid port {0} (must be 0..=65535)")]
    InvalidPort(i32),
    #[error("certificate generation failed: {0}")]
    Cert(#[from] CertError),
    #[error("invalid certificate DER: {0}")]
    InvalidCert(String),
    #[error("failed to create Tokio runtime: {0}")]
    Runtime(std::io::Error),
    #[error("failed to bind WebTransport UDP socket on {addr}: {source}")]
    Bind {
        addr: SocketAddr,
        source: std::io::Error,
    },
}

/// QUIC congestion control and socket profile matching `WebTransportBridge.CongestionMode`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
#[repr(i32)]
pub enum CongestionMode {
    /// Stock `quinn` CUBIC and stock QUIC/UDP defaults (exact 0.4.1 behavior).
    #[default]
    Cubic = 0,
    /// Custom `TesmapsBbr` congestion controller + low-latency QUIC windows and UDP socket tuning.
    Bbr = 1,
    /// Pause-tolerant `HotspotConfig` controller + 128 KiB bounded in-QUIC video pacing + silence probes.
    Hotspot = 2,
}

impl CongestionMode {
    /// Converts a JNI integer code (`0 = Cubic`, `1 = Bbr`, `2 = Hotspot`; unknown -> `Cubic`).
    pub fn from_code(code: i32) -> Self {
        match code {
            1 => Self::Bbr,
            2 => Self::Hotspot,
            _ => Self::Cubic,
        }
    }
}

/// Behavioral QUIC transport flags applied to new client connections.
///
/// Defaults match `0.4.1` verbatim (`Cubic`, 60-frame video queue, unreliable datagram touches off).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct NetworkOptions {
    pub congestion_mode: CongestionMode,
    pub long_queue: bool,
    pub datagram_touch: bool,
}

pub trait ServerCallbacks: Send + Sync + 'static {
    fn on_client_connected(&self, remote_addr: &str);
    fn on_client_disconnected(&self, reason: &str);
    fn on_control_message(&self, json_utf8: &[u8]);
    fn on_touch_event(&self, touch_bytes: &[u8]);
    fn on_server_error(&self, message: &str);

    /// Reports that `frames` more accepted video frames have left the phone (ACKed by QUIC or
    /// evicted from the queue). Every frame for which `send_video` / `send_video_with` returned
    /// `true` is reported at most once (exactly once while its client stays connected).
    /// Called on the network thread: return quickly.
    fn on_video_delivered(&self, frames: u32) {
        let _ = frames;
    }
}

pub struct ServerParams {
    pub bind_ip: IpAddr,
    pub port: u16,
    pub secret: String,
    pub virtual_ip: Ipv4Addr,
    pub epoch_provider: Option<Arc<dyn Fn() -> u64 + Send + Sync>>,
    pub rollover_check_interval: Duration,
}

impl ServerParams {
    pub fn from_strings(
        bind_ip: &str,
        port: i32,
        secret: String,
        virtual_ip: &str,
    ) -> Result<Self, ServerError> {
        let parsed_bind: IpAddr = bind_ip
            .trim()
            .parse()
            .map_err(|_| ServerError::InvalidBindIp(bind_ip.to_string()))?;
        let parsed_port = u16::try_from(port).map_err(|_| ServerError::InvalidPort(port))?;
        let parsed_virtual: Ipv4Addr = virtual_ip
            .trim()
            .parse()
            .map_err(|_| ServerError::Cert(CertError::InvalidIpv4(virtual_ip.to_string())))?;

        Ok(Self {
            bind_ip: parsed_bind,
            port: parsed_port,
            secret,
            virtual_ip: parsed_virtual,
            epoch_provider: None,
            rollover_check_interval: DEFAULT_ROLLOVER_CHECK_INTERVAL,
        })
    }
}

/// The web client stops reconnecting when it receives this.
const REPLACED_JSON: &[u8] = br#"{"type":"replaced"}"#;
const REPLACED_GRACE: Duration = Duration::from_millis(500);

struct ActiveSession {
    id: u64,
    control_tx: mpsc::Sender<Vec<u8>>,
    audio_tx: mpsc::Sender<Vec<u8>>,
    video_queue: Arc<VideoQueue>,
    cancel_tx: watch::Sender<bool>,
    connection: Arc<Connection>,
}

struct SharedState {
    active_session: RwLock<Option<Arc<ActiveSession>>>,
    next_session_id: AtomicU64,
    active_epoch: AtomicU64,
    total_dropped_video: AtomicU64,
    options: watch::Sender<NetworkOptions>,
}

pub struct TesmapsServer {
    local_addr: SocketAddr,
    shared: Arc<SharedState>,
    shutdown_tx: Mutex<Option<watch::Sender<bool>>>,
    done_rx: Mutex<Option<oneshot::Receiver<()>>>,
    owned_runtime: Mutex<Option<Runtime>>,
}

impl TesmapsServer {
    /// Starts the server with its own dedicated single-thread Tokio runtime using default
    /// `0.4.1` [`NetworkOptions`]. Intended for Android JNI and synchronous callers.
    pub fn start_owned(
        params: ServerParams,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        Self::start_owned_with_options(params, NetworkOptions::default(), callbacks)
    }

    /// Starts the server with its own dedicated single-thread Tokio runtime and explicit
    /// initial [`NetworkOptions`].
    pub fn start_owned_with_options(
        params: ServerParams,
        options: NetworkOptions,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        let runtime = RuntimeBuilder::new_multi_thread()
            // A second worker thread only adds futex wakeups: every packet and frame touches the same connection.
            .worker_threads(1)
            .thread_name(THREAD_NAME)
            .enable_all()
            .on_thread_start(configure_worker_thread)
            .build()
            .map_err(ServerError::Runtime)?;

        let handle = runtime.handle().clone();
        Self::start_internal(handle, Some(runtime), params, options, callbacks)
    }

    /// Starts the server on an existing Tokio runtime using default `0.4.1` [`NetworkOptions`].
    pub fn start_on_handle(
        handle: RuntimeHandle,
        params: ServerParams,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        Self::start_on_handle_with_options(handle, params, NetworkOptions::default(), callbacks)
    }

    /// Starts the server on an existing Tokio runtime with explicit initial [`NetworkOptions`].
    pub fn start_on_handle_with_options(
        handle: RuntimeHandle,
        params: ServerParams,
        options: NetworkOptions,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        Self::start_internal(handle, None, params, options, callbacks)
    }

    fn start_internal(
        handle: RuntimeHandle,
        owned_runtime: Option<Runtime>,
        params: ServerParams,
        options: NetworkOptions,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        let epoch_provider: Arc<dyn Fn() -> u64 + Send + Sync> = params
            .epoch_provider
            .unwrap_or_else(|| Arc::new(current_epoch));

        let initial_epoch = epoch_provider();
        let initial_cert = generate_cert(&params.secret, initial_epoch, params.virtual_ip)?;
        let identity = identity_from_cert(&initial_cert)?;
        let bind_addr = SocketAddr::new(params.bind_ip, params.port);
        let wt_config = build_initial_wt_server_config(bind_addr, identity, options)?;

        let endpoint = {
            let _enter = handle.enter();
            Endpoint::server(wt_config).map_err(|source| ServerError::Bind {
                addr: bind_addr,
                source,
            })?
        };
        let local_addr = endpoint.local_addr().unwrap_or(bind_addr);

        let shared = Arc::new(SharedState {
            active_session: RwLock::new(None),
            next_session_id: AtomicU64::new(1),
            active_epoch: AtomicU64::new(initial_epoch),
            total_dropped_video: AtomicU64::new(0),
            options: watch::Sender::new(options),
        });

        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let (done_tx, done_rx) = oneshot::channel();

        let loop_shared = Arc::clone(&shared);
        let loop_secret = params.secret;
        let loop_virtual_ip = params.virtual_ip;
        let loop_rollover_interval = params.rollover_check_interval;

        handle.spawn(async move {
            run_accept_loop(
                endpoint,
                bind_addr,
                loop_secret,
                loop_virtual_ip,
                epoch_provider,
                loop_rollover_interval,
                options.congestion_mode,
                loop_shared,
                callbacks,
                shutdown_rx,
            )
            .await;
            let _ = done_tx.send(());
        });

        Ok(Self {
            local_addr,
            shared,
            shutdown_tx: Mutex::new(Some(shutdown_tx)),
            done_rx: Mutex::new(Some(done_rx)),
            owned_runtime: Mutex::new(owned_runtime),
        })
    }

    pub fn local_addr(&self) -> SocketAddr {
        self.local_addr
    }

    pub fn active_epoch(&self) -> u64 {
        self.shared.active_epoch.load(Ordering::Relaxed)
    }

    /// Returns the currently configured [`NetworkOptions`] for future connections.
    pub fn options(&self) -> NetworkOptions {
        *self.shared.options.borrow()
    }

    /// Applies updated [`NetworkOptions`] for subsequent client connections without restarting
    /// the server or interrupting an active session.
    ///
    /// Note: QUIC `TransportConfig` changes (`Cubic` / `Bbr` / `Hotspot`) take effect via
    /// `endpoint.reload_config(..., false)` (`quinn::Endpoint::set_server_config`); `socket2`
    /// UDP buffer tuning applies when the server starts in `CongestionMode::Bbr`.
    pub fn set_options(&self, options: NetworkOptions) {
        self.shared
            .options
            .send_if_modified(|current| std::mem::replace(current, options) != options);
    }

    /// Returns true if a WebTransport client session is currently active.
    pub fn has_active_session(&self) -> bool {
        match self.shared.active_session.read() {
            Ok(g) => g.is_some(),
            Err(poisoned) => poisoned.into_inner().is_some(),
        }
    }

    pub fn dropped_video_frames(&self) -> u64 {
        let base = self.shared.total_dropped_video.load(Ordering::Relaxed);
        let current = self
            .shared
            .active_session
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|s| s.video_queue.dropped_count()))
            .unwrap_or(0);
        base + current
    }

    pub fn send_video(&self, frame_bytes: Vec<u8>, is_keyframe: bool) -> bool {
        let video_queue = {
            let guard = match self.shared.active_session.read() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            match guard.as_ref() {
                Some(s) => Arc::clone(&s.video_queue),
                None => return false,
            }
        };
        video_queue.push(frame_bytes, is_keyframe)
    }

    /// Zero-copy pooled pre-framed video send: checks out a recycled `[4B len LE][payload]` buffer
    /// from the active session's [`VideoQueue`], invokes `fill` to populate the `payload_len`-byte
    /// payload directly (e.g., via JNI `GetByteArrayRegion`), and enqueues it for single-write QUIC
    /// delivery. If no client is connected or the frame would be dropped, `fill` is never called.
    pub fn send_video_with<F>(&self, payload_len: usize, is_keyframe: bool, fill: F) -> bool
    where
        F: FnOnce(&mut [u8]) -> bool,
    {
        let video_queue = {
            let guard = match self.shared.active_session.read() {
                Ok(g) => g,
                Err(poisoned) => poisoned.into_inner(),
            };
            match guard.as_ref() {
                Some(s) => Arc::clone(&s.video_queue),
                None => return false,
            }
        };
        if !video_queue.reserve_or_drop(is_keyframe) {
            return false;
        }
        let mut framed = video_queue.checkout_prefixed(payload_len);
        if !fill(framed.payload_mut()) {
            return false;
        }
        video_queue.push_prefixed(framed, is_keyframe)
    }

    pub fn send_audio(&self, frame_bytes: Vec<u8>) -> bool {
        let session = match self.shared.active_session.read() {
            Ok(g) => g.clone(),
            Err(poisoned) => poisoned.into_inner().clone(),
        };
        match session {
            Some(s) => s.audio_tx.try_send(frame_bytes).is_ok(),
            None => false,
        }
    }

    pub fn send_control(&self, json_utf8: Vec<u8>) -> bool {
        let session = match self.shared.active_session.read() {
            Ok(g) => g.clone(),
            Err(poisoned) => poisoned.into_inner().clone(),
        };
        match session {
            Some(s) => s.control_tx.try_send(json_utf8).is_ok(),
            None => false,
        }
    }

    /// Signals clean shutdown and waits briefly for the accept loop and UDP socket to close.
    /// Safe to call from any thread (including non-Tokio JNI threads).
    pub fn stop(&self) {
        if let Some(tx) = self
            .shutdown_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            let _ = tx.send(true);
        }

        let maybe_done = self
            .done_rx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
        let maybe_rt = self
            .owned_runtime
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();

        if let Some(rt) = maybe_rt {
            if let Some(done_rx) = maybe_done {
                rt.block_on(async {
                    let _ = tokio::time::timeout(Duration::from_millis(750), done_rx).await;
                });
            }
            rt.shutdown_timeout(Duration::from_millis(500));
        }
    }

    /// Async shutdown helper for callers running inside an external Tokio runtime.
    pub async fn stop_async(&self) {
        if let Some(tx) = self
            .shutdown_tx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take()
        {
            let _ = tx.send(true);
        }
        let maybe_done = self
            .done_rx
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .take();
        if let Some(done_rx) = maybe_done {
            let _ = tokio::time::timeout(Duration::from_millis(750), done_rx).await;
        }
    }
}

impl Drop for TesmapsServer {
    fn drop(&mut self) {
        self.stop();
    }
}

/// Ensures Tokio worker threads show up as `tesmaps-wt` in `/proc/self/task/*/comm` on Android
/// and run at urgent-display priority (-8) so video/touch scheduling stays ahead of background work.
fn configure_worker_thread() {
    #[cfg(target_os = "android")]
    unsafe {
        // SAFETY: PR_SET_NAME copies up to 16 bytes (including NUL terminator) into task->comm.
        let _ = libc::prctl(
            libc::PR_SET_NAME,
            c"tesmaps-wt".as_ptr() as libc::c_ulong,
            0usize,
            0usize,
            0usize,
        );
        // SAFETY: 0 targets the calling thread; -8 is Android's THREAD_PRIORITY_URGENT_DISPLAY.
        if libc::setpriority(libc::PRIO_PROCESS, 0, -8) != 0 {
            tracing::warn!("cannot raise the priority of a network thread");
        }
    }
}

fn identity_from_cert(cert: &GeneratedCert) -> Result<Identity, ServerError> {
    let wt_cert = wtransport::tls::Certificate::from_der(cert.cert_der.clone())
        .map_err(|e| ServerError::InvalidCert(format!("{e:?}")))?;
    let wt_key = wtransport::tls::PrivateKey::from_der_pkcs8(cert.pkcs8_key_der.clone());
    Ok(Identity::new(
        wtransport::tls::CertificateChain::single(wt_cert),
        wt_key,
    ))
}

/// Builds the QUIC `TransportConfig` for the requested [`CongestionMode`].
pub(crate) fn build_transport_config(mode: CongestionMode) -> quinn::TransportConfig {
    let mut transport = quinn::TransportConfig::default();
    transport
        .keep_alive_interval(Some(QUIC_KEEP_ALIVE_INTERVAL))
        .max_idle_timeout(Some(
            QUIC_IDLE_TIMEOUT
                .try_into()
                .expect("20s is a valid QUIC idle timeout"),
        ));

    match mode {
        CongestionMode::Cubic => {
            // Exact 0.4.1 behavior: stock quinn CUBIC and default QUIC windows / initial RTT.
        }
        CongestionMode::Bbr => {
            // Low-latency BBR (fixes quinn-proto's startup 200ms ProbeRtt stall and batched-ACK BW bug)
            // avoids both CUBIC's 50% cwnd collapse on cabin Wi-Fi loss and megabyte bufferbloat.
            transport
                .congestion_controller_factory(Arc::new(TesmapsBbrConfig::default()))
                .initial_rtt(QUIC_BBR_INITIAL_RTT)
                .send_window(QUIC_BBR_SEND_WINDOW_BYTES)
                .send_fairness(false)
                .stream_receive_window(quinn::VarInt::from_u32(QUIC_BBR_STREAM_RECV_WINDOW_BYTES))
                .receive_window(quinn::VarInt::from_u32(QUIC_BBR_CONN_RECV_WINDOW_BYTES))
                .datagram_receive_buffer_size(Some(QUIC_BBR_DATAGRAM_BUFFER_BYTES))
                .datagram_send_buffer_size(QUIC_BBR_DATAGRAM_BUFFER_BYTES);
        }
        CongestionMode::Hotspot => {
            // Pause-tolerant Hotspot controller + 100ms initial RTT; video stream bounds in-QUIC
            // bytes via LinkState::video_limit() (64-128 KiB) and sends 1-byte probes during silence.
            transport
                .initial_rtt(crate::link::INITIAL_RTT)
                .congestion_controller_factory(Arc::new(crate::link::HotspotConfig));
        }
    }

    transport
}

/// Binds a UDP socket tuned for `CongestionMode::Bbr` with generous `SO_SNDBUF`/`SO_RCVBUF`.
///
/// Note: DSCP/TOS is intentionally not set at the socket level because `quinn-udp` attaches a
/// per-packet `IP_TOS` / `IPV6_TCLASS` ECN cmsg with the upper 6 DSCP bits zeroed on every
/// `sendmsg`, overriding any socket-level TOS value.
fn bind_tuned_udp_socket(bind_addr: SocketAddr) -> std::io::Result<std::net::UdpSocket> {
    let domain = match bind_addr {
        SocketAddr::V4(_) => socket2::Domain::IPV4,
        SocketAddr::V6(_) => socket2::Domain::IPV6,
    };
    let socket = socket2::Socket::new(
        domain,
        socket2::Type::DGRAM,
        Some(socket2::Protocol::UDP),
    )?;

    for &size in &UDP_SND_BUF_CANDIDATES {
        if socket.set_send_buffer_size(size).is_ok() {
            break;
        }
    }
    let _ = socket.set_recv_buffer_size(UDP_RCV_BUF_BYTES);

    socket.bind(&bind_addr.into())?;
    Ok(std::net::UdpSocket::from(socket))
}

fn build_initial_wt_server_config(
    bind_addr: SocketAddr,
    identity: Identity,
    options: NetworkOptions,
) -> Result<ServerConfig, ServerError> {
    let transport = build_transport_config(options.congestion_mode);
    match options.congestion_mode {
        CongestionMode::Bbr => {
            let udp_socket =
                bind_tuned_udp_socket(bind_addr).map_err(|source| ServerError::Bind {
                    addr: bind_addr,
                    source,
                })?;
            Ok(ServerConfig::builder()
                .with_bind_socket(udp_socket)
                .with_custom_transport(identity, transport)
                .build())
        }
        CongestionMode::Cubic | CongestionMode::Hotspot => Ok(ServerConfig::builder()
            .with_bind_address(bind_addr)
            .with_custom_transport(identity, transport)
            .build()),
    }
}

/// Builds a ServerConfig for `endpoint.reload_config(..., false)` without re-binding UDP.
fn build_wt_server_config_for_reload(
    bind_addr: SocketAddr,
    identity: Identity,
    options: NetworkOptions,
) -> ServerConfig {
    ServerConfig::builder()
        .with_bind_address(bind_addr)
        .with_custom_transport(identity, build_transport_config(options.congestion_mode))
        .build()
}

#[allow(clippy::too_many_arguments)]
async fn run_accept_loop(
    endpoint: Endpoint<endpoint_side::Server>,
    bind_addr: SocketAddr,
    secret: String,
    virtual_ip: Ipv4Addr,
    epoch_provider: Arc<dyn Fn() -> u64 + Send + Sync>,
    rollover_interval: Duration,
    mut loaded_mode: CongestionMode,
    shared: Arc<SharedState>,
    callbacks: Arc<dyn ServerCallbacks>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let mut options_rx = shared.options.subscribe();
    let mut rollover_tick = tokio::time::interval(rollover_interval);
    rollover_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    // Consume the immediate first tick so we wait one full interval before checking again.
    rollover_tick.tick().await;

    loop {
        tokio::select! {
            biased;
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
            Ok(()) = options_rx.changed() => {
                let next_options = *options_rx.borrow_and_update();
                if next_options.congestion_mode != loaded_mode {
                    let epoch = shared.active_epoch.load(Ordering::Relaxed);
                    if load_certificate(
                        &endpoint,
                        bind_addr,
                        &secret,
                        virtual_ip,
                        epoch,
                        next_options,
                        &shared,
                        &*callbacks,
                    ) {
                        loaded_mode = next_options.congestion_mode;
                    }
                }
            }
            _ = rollover_tick.tick() => {
                rotate_certificate(
                    &endpoint,
                    bind_addr,
                    &secret,
                    virtual_ip,
                    epoch_provider(),
                    &shared,
                    &*callbacks,
                );
            }
            incoming = endpoint.accept() => {
                rotate_certificate(
                    &endpoint,
                    bind_addr,
                    &secret,
                    virtual_ip,
                    epoch_provider(),
                    &shared,
                    &*callbacks,
                );
                let sess_shared = Arc::clone(&shared);
                let sess_callbacks = Arc::clone(&callbacks);
                let sess_shutdown = shutdown_rx.clone();
                tokio::spawn(async move {
                    handle_incoming_session(incoming, sess_shared, sess_callbacks, sess_shutdown)
                        .await;
                });
            }
        }
    }

    // Important: drop `endpoint.accept()` future BEFORE closing the endpoint so wtransport
    // never panics on `Endpoint::accept`. Close any active session cleanly first.
    let active = {
        let mut guard = shared
            .active_session
            .write()
            .unwrap_or_else(|e| e.into_inner());
        guard.take()
    };
    if let Some(session) = active {
        shared
            .total_dropped_video
            .fetch_add(session.video_queue.dropped_count(), Ordering::Relaxed);
        let _ = session.cancel_tx.send(true);
        session.video_queue.close();
        session
            .connection
            .close(VarInt::from_u32(0), b"server_stop");
        callbacks.on_client_disconnected("server stopped");
    }

    endpoint.close(VarInt::from_u32(0), b"server_stop");
    let _ = tokio::time::timeout(Duration::from_millis(250), endpoint.wait_idle()).await;
}

/// Loads the certificate of `epoch` if the server still serves another epoch. Open connections stay.
fn rotate_certificate(
    endpoint: &Endpoint<endpoint_side::Server>,
    bind_addr: SocketAddr,
    secret: &str,
    virtual_ip: Ipv4Addr,
    epoch: u64,
    shared: &SharedState,
    callbacks: &dyn ServerCallbacks,
) {
    if epoch != shared.active_epoch.load(Ordering::Relaxed) {
        let options = *shared.options.borrow();
        let _ = load_certificate(
            endpoint, bind_addr, secret, virtual_ip, epoch, options, shared, callbacks,
        );
    }
}

/// Reloads the endpoint's server config with `epoch`'s deterministic cert and `options`.
#[allow(clippy::too_many_arguments)]
fn load_certificate(
    endpoint: &Endpoint<endpoint_side::Server>,
    bind_addr: SocketAddr,
    secret: &str,
    virtual_ip: Ipv4Addr,
    epoch: u64,
    options: NetworkOptions,
    shared: &SharedState,
    callbacks: &dyn ServerCallbacks,
) -> bool {
    let loaded = generate_cert(secret, epoch, virtual_ip)
        .map_err(ServerError::from)
        .and_then(|cert| identity_from_cert(&cert))
        .map_err(|e| e.to_string())
        .and_then(|identity| {
            endpoint
                .reload_config(
                    build_wt_server_config_for_reload(bind_addr, identity, options),
                    false,
                )
                .map_err(|e| e.to_string())
        });
    match loaded {
        Ok(()) => {
            shared.active_epoch.store(epoch, Ordering::Relaxed);
            tracing::info!(
                epoch,
                virtual_ip = %virtual_ip,
                ?options,
                "loaded WebTransport certificate and transport options"
            );
            true
        }
        Err(e) => {
            let msg = format!("failed to reload WebTransport config for epoch {epoch}: {e}");
            tracing::error!("{msg}");
            callbacks.on_server_error(&msg);
            false
        }
    }
}

async fn handle_incoming_session(
    incoming: wtransport::endpoint::IncomingSession,
    shared: Arc<SharedState>,
    callbacks: Arc<dyn ServerCallbacks>,
    mut server_shutdown_rx: watch::Receiver<bool>,
) {
    let session_request = match incoming.await {
        Ok(req) => req,
        Err(e) => {
            tracing::debug!("incoming WebTransport handshake failed: {e}");
            return;
        }
    };

    let path = session_request.path();
    if path != "/wt" && !path.starts_with("/wt?") {
        tracing::warn!(path = %path, "rejecting WebTransport session for unexpected path");
        session_request.not_found().await;
        return;
    }

    let remote_addr = session_request.remote_address().to_string();
    let connection = match session_request.accept().await {
        Ok(conn) => Arc::new(conn),
        Err(e) => {
            tracing::warn!(remote = %remote_addr, "failed to accept WebTransport session: {e}");
            return;
        }
    };

    let session_options = *shared.options.borrow();
    let session_id = shared.next_session_id.fetch_add(1, Ordering::Relaxed);
    let (control_tx, control_rx) = mpsc::channel::<Vec<u8>>(CONTROL_CHANNEL_CAP);
    let (audio_tx, audio_rx) = mpsc::channel::<Vec<u8>>(AUDIO_CHANNEL_CAP);
    let capacity = if session_options.long_queue {
        LONG_VIDEO_QUEUE_CAPACITY
    } else {
        SHORT_VIDEO_QUEUE_CAPACITY
    };
    let video_queue = Arc::new(VideoQueue::new(capacity));
    let (cancel_tx, mut cancel_rx) = watch::channel(false);

    let new_session = Arc::new(ActiveSession {
        id: session_id,
        control_tx,
        audio_tx,
        video_queue: Arc::clone(&video_queue),
        cancel_tx: cancel_tx.clone(),
        connection: Arc::clone(&connection),
    });

    // Replace any existing active session so rapid Tesla Wi-Fi reconnects succeed immediately.
    let previous = {
        let mut guard = shared
            .active_session
            .write()
            .unwrap_or_else(|e| e.into_inner());
        guard.replace(Arc::clone(&new_session))
    };
    if let Some(old) = previous {
        shared
            .total_dropped_video
            .fetch_add(old.video_queue.dropped_count(), Ordering::Relaxed);
        old.video_queue.close();
        // Chrome does not expose the QUIC close reason, so tell the old page first. Without this it would reconnect
        // and take the stream back.
        let _ = old.control_tx.try_send(REPLACED_JSON.to_vec());
        tokio::spawn(async move {
            let _ = tokio::time::timeout(REPLACED_GRACE, old.connection.closed()).await;
            let _ = old.cancel_tx.send(true);
            old.connection
                .close(VarInt::from_u32(0), b"session_replaced");
        });
        callbacks.on_client_disconnected("replaced by new client");
    }

    callbacks.on_client_connected(&remote_addr);

    // Task A: Server -> Client Video Unidirectional Stream (pooled zero-copy + delivery reporting
    // + optional Hotspot pacing/probes).
    let video_task = tokio::spawn(run_video_stream(
        Arc::clone(&connection),
        Arc::clone(&video_queue),
        Arc::clone(&callbacks),
        cancel_rx.clone(),
    ));

    // Task B: Client-opened Control Bidirectional Stream (JSON 0x01, Audio 0x02, Touch 0x10).
    let ctrl_conn = Arc::clone(&connection);
    let ctrl_callbacks = Arc::clone(&callbacks);
    let ctrl_cancel_rx = cancel_rx.clone();
    let ctrl_task = tokio::spawn(async move {
        run_control_bidi_stream(ctrl_conn, control_rx, audio_rx, ctrl_callbacks, ctrl_cancel_rx)
            .await;
    });

    // Task C: Unreliable WebTransport Datagram Receiver.
    // Always drains `[0x00]` heartbeat datagrams silently; dispatches valid `0x10` touches only
    // when `session_options.datagram_touch` is true.
    let accept_datagram_touch = session_options.datagram_touch;
    let dgram_conn = Arc::clone(&connection);
    let dgram_callbacks = Arc::clone(&callbacks);
    let mut dgram_cancel_rx = cancel_rx.clone();
    let dgram_task = tokio::spawn(async move {
        loop {
            tokio::select! {
                biased;
                res = dgram_cancel_rx.changed() => {
                    if res.is_err() || *dgram_cancel_rx.borrow() {
                        break;
                    }
                }
                dgram = dgram_conn.receive_datagram() => {
                    match dgram {
                        Ok(d) => {
                            let bytes: &[u8] = &d;
                            if is_heartbeat_datagram(bytes) {
                                continue;
                            }
                            if accept_datagram_touch && is_valid_touch_datagram(bytes) {
                                dgram_callbacks.on_touch_event(bytes);
                            }
                        }
                        Err(e) => {
                            tracing::debug!("datagram receive loop ended: {e}");
                            break;
                        }
                    }
                }
            }
        }
    });

    // Wait for client disconnect, session replacement, or server shutdown.
    let disconnect_reason = tokio::select! {
        err = connection.closed() => format!("{err}"),
        res = cancel_rx.changed() => {
            if res.is_ok() && *cancel_rx.borrow() {
                "session cancelled".to_string()
            } else {
                "session closed".to_string()
            }
        }
        res = server_shutdown_rx.changed() => {
            if res.is_err() || *server_shutdown_rx.borrow() {
                "server stopped".to_string()
            } else {
                "session closed".to_string()
            }
        }
    };

    let _ = cancel_tx.send(true);
    video_queue.close();
    video_task.abort();
    ctrl_task.abort();
    dgram_task.abort();

    // Only clear slot and fire on_client_disconnected if we are STILL the active session.
    let was_active = {
        let mut guard = shared
            .active_session
            .write()
            .unwrap_or_else(|e| e.into_inner());
        if guard.as_ref().is_some_and(|s| s.id == session_id) {
            if let Some(removed) = guard.take() {
                shared
                    .total_dropped_video
                    .fetch_add(removed.video_queue.dropped_count(), Ordering::Relaxed);
            }
            true
        } else {
            false
        }
    };

    if was_active {
        callbacks.on_client_disconnected(&disconnect_reason);
    }
}

async fn run_video_stream(
    connection: Arc<Connection>,
    queue: Arc<VideoQueue>,
    callbacks: Arc<dyn ServerCallbacks>,
    mut cancel_rx: watch::Receiver<bool>,
) {
    let mut stream = tokio::select! {
        biased;
        res = cancel_rx.changed() => {
            let _ = res;
            return;
        }
        opened = async {
            match connection.open_uni().await {
                Ok(opening) => opening.await.map_err(|e| e.to_string()),
                Err(e) => Err(e.to_string()),
            }
        } => {
            match opened {
                Ok(stream) => stream,
                Err(e) => {
                    tracing::debug!("cannot open video uni stream: {e}");
                    return;
                }
            }
        }
    };

    // Lower priority than Control+Audio stream so touch/ping/audio never stall behind IDR frames.
    stream.set_priority(0);
    let link = LinkState::of(connection.quic_connection());
    let probe = || {
        let _ = connection.send_datagram(PROBE);
    };
    let report = |frames| callbacks.on_video_delivered(frames);
    send_video(stream.quic_stream_mut(), &queue, link, probe, report).await;
}

async fn run_control_bidi_stream(
    connection: Arc<Connection>,
    mut control_rx: mpsc::Receiver<Vec<u8>>,
    mut audio_rx: mpsc::Receiver<Vec<u8>>,
    callbacks: Arc<dyn ServerCallbacks>,
    mut cancel_rx: watch::Receiver<bool>,
) {
    let (mut ctrl_send, mut ctrl_recv) = tokio::select! {
        biased;
        res = cancel_rx.changed() => {
            if res.is_err() || *cancel_rx.borrow() {
                return;
            }
            return;
        }
        accepted = connection.accept_bi() => {
            match accepted {
                Ok(pair) => pair,
                Err(e) => {
                    tracing::debug!("accept_bi ended before control stream opened: {e}");
                    return;
                }
            }
        }
    };

    // Prioritize Control + Audio strictly above Video Uni stream.
    ctrl_send.set_priority(10);

    let mut reader_cancel = cancel_rx.clone();
    let reader_callbacks = Arc::clone(&callbacks);
    let reader = tokio::spawn(async move {
        let mut frame_reader = ControlFrameReader::new();
        loop {
            tokio::select! {
                biased;
                res = reader_cancel.changed() => {
                    if res.is_err() || *reader_cancel.borrow() {
                        break;
                    }
                }
                frame = frame_reader.next_frame(&mut ctrl_recv, |msg_type, payload| {
                    match msg_type {
                        MSG_TYPE_CONTROL_JSON => reader_callbacks.on_control_message(payload),
                        MSG_TYPE_TOUCH_BINARY => reader_callbacks.on_touch_event(payload),
                        other => {
                            tracing::warn!("ignoring unexpected inbound control msgType=0x{other:02x}");
                        }
                    }
                }) => {
                    match frame {
                        Ok(true) => {}
                        Ok(false) => break,
                        Err(e) => {
                            tracing::debug!("control stream read ended: {e}");
                            break;
                        }
                    }
                }
            }
        }
    });

    let writer = tokio::spawn(async move {
        let mut scratch = Vec::with_capacity(4096);
        loop {
            tokio::select! {
                biased;
                res = cancel_rx.changed() => {
                    if res.is_err() || *cancel_rx.borrow() {
                        break;
                    }
                }
                maybe_ctrl = control_rx.recv() => {
                    match maybe_ctrl {
                        Some(json) => {
                            if let Err(e) = write_control_frame_with_buf(&mut ctrl_send, MSG_TYPE_CONTROL_JSON, &json, &mut scratch).await {
                                tracing::debug!("control json write ended: {e}");
                                break;
                            }
                        }
                        None => break,
                    }
                }
                maybe_audio = audio_rx.recv() => {
                    match maybe_audio {
                        Some(pcm) => {
                            if let Err(e) = write_control_frame_with_buf(&mut ctrl_send, MSG_TYPE_AUDIO_PCM, &pcm, &mut scratch).await {
                                tracing::debug!("audio pcm write ended: {e}");
                                break;
                            }
                        }
                        None => break,
                    }
                }
            }
        }
        let _ = ctrl_send.finish().await;
    });

    let _ = tokio::join!(reader, writer);
}

/// QUIC configurations of the phone and a trusting car, for virtual-clock tests without a socket.
#[cfg(test)]
pub(crate) fn test_configs(
    phone: SocketAddr,
    transport: quinn::TransportConfig,
) -> (quinn::ServerConfig, quinn::ClientConfig) {
    let certs =
        tesmaps_cert::generate_epoch_window("TESMAPS1", current_epoch(), Ipv4Addr::LOCALHOST)
            .unwrap();
    let server = ServerConfig::builder()
        .with_bind_address(phone)
        .with_custom_transport(identity_from_cert(&certs[0]).unwrap(), transport)
        .build();
    let hashes = certs
        .iter()
        .map(|c| wtransport::tls::Sha256Digest::new(c.sha256_hash));
    let client = wtransport::ClientConfig::builder()
        .with_bind_default()
        .with_server_certificate_hashes(hashes)
        .build();
    (server.quic_config().clone(), client.quic_config().clone())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::bbr::TesmapsBbr;
    use crate::wire::{read_control_frame, write_control_frame};
    use std::net::Ipv4Addr;
    use std::sync::atomic::{AtomicU32, AtomicUsize};
    use std::time::Instant;
    use wtransport::tls::Sha256Digest;
    use wtransport::ClientConfig;

    struct TestCallbacks {
        connected: AtomicUsize,
        disconnected: AtomicUsize,
        delivered: AtomicU32,
        controls: Mutex<Vec<Vec<u8>>>,
        touches: Mutex<Vec<Vec<u8>>>,
        touch_rx_times: Mutex<Vec<Instant>>,
        errors: Mutex<Vec<String>>,
    }

    impl TestCallbacks {
        fn new() -> Self {
            Self {
                connected: AtomicUsize::new(0),
                disconnected: AtomicUsize::new(0),
                delivered: AtomicU32::new(0),
                controls: Mutex::new(Vec::new()),
                touches: Mutex::new(Vec::new()),
                touch_rx_times: Mutex::new(Vec::new()),
                errors: Mutex::new(Vec::new()),
            }
        }
    }

    impl ServerCallbacks for TestCallbacks {
        fn on_client_connected(&self, _remote_addr: &str) {
            self.connected.fetch_add(1, Ordering::SeqCst);
        }
        fn on_client_disconnected(&self, _reason: &str) {
            self.disconnected.fetch_add(1, Ordering::SeqCst);
        }
        fn on_control_message(&self, json_utf8: &[u8]) {
            self.controls.lock().unwrap().push(json_utf8.to_vec());
        }
        fn on_touch_event(&self, touch_bytes: &[u8]) {
            self.touch_rx_times.lock().unwrap().push(Instant::now());
            self.touches.lock().unwrap().push(touch_bytes.to_vec());
        }
        fn on_server_error(&self, message: &str) {
            self.errors.lock().unwrap().push(message.to_string());
        }
        fn on_video_delivered(&self, frames: u32) {
            self.delivered.fetch_add(frames, Ordering::SeqCst);
        }
    }

    fn build_client_endpoint(epoch: u64) -> Endpoint<endpoint_side::Client> {
        let certs =
            tesmaps_cert::generate_epoch_window("TESMAPS1", epoch, Ipv4Addr::LOCALHOST).unwrap();
        let hashes: Vec<Sha256Digest> = certs
            .iter()
            .map(|c| Sha256Digest::new(c.sha256_hash))
            .collect();
        let client_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes(hashes)
            .build();
        Endpoint::client(client_cfg).expect("client endpoint")
    }

    #[test]
    fn default_network_options_and_codes_match_0_4_1() {
        let opts = NetworkOptions::default();
        assert_eq!(opts.congestion_mode, CongestionMode::Cubic);
        assert!(!opts.long_queue);
        assert!(!opts.datagram_touch);

        assert_eq!(CongestionMode::Cubic as i32, 0);
        assert_eq!(CongestionMode::Bbr as i32, 1);
        assert_eq!(CongestionMode::Hotspot as i32, 2);
        assert_eq!(CongestionMode::from_code(0), CongestionMode::Cubic);
        assert_eq!(CongestionMode::from_code(1), CongestionMode::Bbr);
        assert_eq!(CongestionMode::from_code(2), CongestionMode::Hotspot);
        assert_eq!(CongestionMode::from_code(-1), CongestionMode::Cubic);
        assert_eq!(CongestionMode::from_code(99), CongestionMode::Cubic);

        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        assert_eq!(params.rollover_check_interval, Duration::from_secs(600));
    }

    #[tokio::test]
    async fn full_webtransport_e2e_streams_reconnect_and_epoch_rollover() {
        let epoch_clock = Arc::new(AtomicU64::new(tesmaps_cert::current_epoch()));
        let clock_clone = Arc::clone(&epoch_clock);

        let cb = Arc::new(TestCallbacks::new());
        let params = ServerParams {
            bind_ip: IpAddr::V4(Ipv4Addr::LOCALHOST),
            port: 0,
            secret: "TESMAPS1".to_string(),
            virtual_ip: Ipv4Addr::LOCALHOST,
            epoch_provider: Some(Arc::new(move || clock_clone.load(Ordering::SeqCst))),
            rollover_check_interval: Duration::from_millis(50),
        };

        let server =
            TesmapsServer::start_on_handle(tokio::runtime::Handle::current(), params, cb.clone())
                .expect("start server");
        let port = server.local_addr().port();

        let ep0 = epoch_clock.load(Ordering::SeqCst);
        let client_ep = build_client_endpoint(ep0);
        let url = format!("https://127.0.0.1:{port}/wt");

        let conn = client_ep.connect(&url).await.expect("connect /wt");

        // Open Control Bidi Stream from client.
        let (mut c_send, mut c_recv) = conn.open_bi().await.unwrap().await.unwrap();

        // Send 0x01 control JSON and 0x10 touch binary from client -> server.
        let ping_json = br#"{"type":"ping","ts":42}"#;
        write_control_frame(&mut c_send, MSG_TYPE_CONTROL_JSON, ping_json)
            .await
            .unwrap();
        let touch = vec![0x10, 0x00, 0x00, 0x01, 1, 0, 100, 0, 200, 0, 0, 0];
        write_control_frame(&mut c_send, MSG_TYPE_TOUCH_BINARY, &touch)
            .await
            .unwrap();

        // Server -> Client: Control JSON + Audio PCM + Video Uni frame.
        tokio::time::sleep(Duration::from_millis(50)).await;
        assert!(server.send_control(br#"{"type":"pong","ts":42}"#.to_vec()));
        let audio = crate::wire::encode_audio_pcm_frame(1, 0x04, 48_000, 1000, &[1, 2, 3, 4]);
        assert!(server.send_audio(audio.clone()));

        let video_frame = vec![
            0x01, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x80, 0x07, 0x38, 0x04, 0, 0, 0, 1, 0x67,
        ];
        assert!(server.send_video(video_frame.clone(), true));

        // Client reads Control JSON + Audio PCM back from Control Bidi Stream.
        let (t1, p1) = read_control_frame(&mut c_recv).await.unwrap().unwrap();
        assert_eq!(t1, MSG_TYPE_CONTROL_JSON);
        assert_eq!(p1, br#"{"type":"pong","ts":42}"#);

        let (t2, p2) = read_control_frame(&mut c_recv).await.unwrap().unwrap();
        assert_eq!(t2, MSG_TYPE_AUDIO_PCM);
        assert_eq!(p2, audio);

        // Client accepts Video Uni Stream and reads length-prefixed video frame.
        let mut v_recv = conn.accept_uni().await.expect("accept video uni");
        let mut len_buf = [0u8; 4];
        v_recv.read_exact(&mut len_buf).await.unwrap();
        let vlen = u32::from_le_bytes(len_buf) as usize;
        let mut v_buf = vec![0u8; vlen];
        v_recv.read_exact(&mut v_buf).await.unwrap();
        assert_eq!(v_buf, video_frame);

        // Wait briefly for QUIC ACK to report exact-once video delivery on Cubic.
        for _ in 0..50 {
            if cb.delivered.load(Ordering::SeqCst) >= 1 {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert_eq!(cb.delivered.load(Ordering::SeqCst), 1);

        // Verify server callbacks received both client control & touch payloads.
        assert_eq!(cb.connected.load(Ordering::SeqCst), 1);
        assert_eq!(cb.controls.lock().unwrap().as_slice(), &[ping_json.to_vec()]);
        assert_eq!(cb.touches.lock().unwrap().as_slice(), &[touch]);

        // Disconnect client cleanly and verify server stays alive for reconnect.
        conn.close(VarInt::from_u32(0), b"bye");
        tokio::time::sleep(Duration::from_millis(80)).await;
        assert_eq!(cb.disconnected.load(Ordering::SeqCst), 1);

        // Trigger automatic epoch rollover to epoch + 1 (without restarting UDP server!).
        let ep1 = ep0 + 1;
        epoch_clock.store(ep1, Ordering::SeqCst);
        tokio::time::sleep(Duration::from_millis(150)).await;
        assert_eq!(server.active_epoch(), ep1);

        // Connecting with ep1's hash reaches cert validity check (NotValidYet, since ep1 is
        // in the future), proving the live QUIC endpoint actually rotated its TLS cert!
        let rotated_cert = generate_cert("TESMAPS1", ep1, Ipv4Addr::LOCALHOST).unwrap();
        let client_future_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes([Sha256Digest::new(rotated_cert.sha256_hash)])
            .build();
        let client_future_ep = Endpoint::client(client_future_cfg).unwrap();
        let err_str = format!(
            "{:?}",
            client_future_ep
                .connect(&url)
                .await
                .expect_err("future epoch cert must be NotValidYet")
        );
        assert!(
            err_str.contains("NotValidYet"),
            "expected NotValidYet for future epoch cert, got: {err_str}"
        );

        // Rotate back to valid current epoch and verify a fresh client reconnects seamlessly.
        epoch_clock.store(ep0, Ordering::SeqCst);
        tokio::time::sleep(Duration::from_millis(150)).await;
        assert_eq!(server.active_epoch(), ep0);

        let cur_cert = generate_cert("TESMAPS1", ep0, Ipv4Addr::LOCALHOST).unwrap();
        let client2_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes([Sha256Digest::new(cur_cert.sha256_hash)])
            .build();
        let client2_ep = Endpoint::client(client2_cfg).unwrap();
        let conn2 = client2_ep
            .connect(&url)
            .await
            .expect("reconnect after epoch reload");
        assert_eq!(cb.connected.load(Ordering::SeqCst), 2);

        // A second page takes over: the first one is told why, and only then loses its connection.
        let (mut send2, mut recv2) = conn2.open_bi().await.unwrap().await.unwrap();
        write_control_frame(&mut send2, MSG_TYPE_CONTROL_JSON, ping_json)
            .await
            .unwrap();
        tokio::time::sleep(Duration::from_millis(50)).await;
        let conn3 = client2_ep.connect(&url).await.expect("second page");
        let (t3, p3) = read_control_frame(&mut recv2).await.unwrap().unwrap();
        assert_eq!((t3, p3.as_slice()), (MSG_TYPE_CONTROL_JSON, REPLACED_JSON));
        tokio::time::timeout(Duration::from_secs(2), conn2.closed())
            .await
            .expect("the replaced connection is closed");
        assert_eq!(cb.connected.load(Ordering::SeqCst), 3);
        assert_eq!(cb.disconnected.load(Ordering::SeqCst), 2);

        conn3.close(VarInt::from_u32(0), b"done");
        server.stop_async().await;
    }

    #[tokio::test]
    async fn datagram_touch_off_ignores_datagrams_and_heartbeats_while_bidi_touch_works() {
        let cb = Arc::new(TestCallbacks::new());
        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        // Default options: datagram_touch = false (0.4.1 behavior).
        let server =
            TesmapsServer::start_on_handle(tokio::runtime::Handle::current(), params, cb.clone())
                .expect("start server");
        let port = server.local_addr().port();

        let client_ep = build_client_endpoint(server.active_epoch());
        let conn = client_ep
            .connect(format!("https://127.0.0.1:{port}/wt"))
            .await
            .unwrap();
        let (mut c_send, _c_recv) = conn.open_bi().await.unwrap().await.unwrap();
        let _v_recv = conn.accept_uni().await.unwrap();

        // Send [0x00] heartbeats and valid 0x10 touch datagrams: all must be ignored cleanly.
        for _ in 0..5 {
            conn.send_datagram([0x00]).unwrap();
            conn.send_datagram([0x10, 0x02, 0x00, 0x01, 1, 0, 100, 0, 200, 0, 0, 0])
                .unwrap();
        }

        // Reliable touch over control bidi MUST still work.
        let down = vec![0x10, 0x00, 0x00, 0x01, 1, 0, 100, 0, 200, 0, 0, 0];
        write_control_frame(&mut c_send, MSG_TYPE_TOUCH_BINARY, &down)
            .await
            .unwrap();

        tokio::time::sleep(Duration::from_millis(80)).await;
        assert!(cb.errors.lock().unwrap().is_empty());
        assert_eq!(cb.disconnected.load(Ordering::SeqCst), 0);
        assert_eq!(cb.touches.lock().unwrap().as_slice(), &[down]);

        conn.close(VarInt::from_u32(0), b"done");
        server.stop_async().await;
    }

    #[tokio::test]
    async fn datagram_touch_on_dispatches_valid_touches_and_ignores_heartbeats_and_malformed() {
        let cb = Arc::new(TestCallbacks::new());
        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        let options = NetworkOptions {
            congestion_mode: CongestionMode::Cubic,
            long_queue: false,
            datagram_touch: true,
        };
        let server = TesmapsServer::start_on_handle_with_options(
            tokio::runtime::Handle::current(),
            params,
            options,
            cb.clone(),
        )
        .expect("start server");
        let port = server.local_addr().port();

        let client_ep = build_client_endpoint(server.active_epoch());
        let conn = client_ep
            .connect(format!("https://127.0.0.1:{port}/wt"))
            .await
            .unwrap();

        let (mut c_send, _c_recv) = conn.open_bi().await.unwrap().await.unwrap();
        let _v_recv = conn.accept_uni().await.unwrap();

        // Heartbeat [0x00] and malformed datagrams must be silently ignored without error.
        conn.send_datagram([0x00]).unwrap();
        conn.send_datagram([0x10, 0x02, 0x00, 0x01, 0, 0]).unwrap(); // too short
        conn.send_datagram([0x01, 0x02, 0x00, 0x01, 0, 0, 0, 0, 0, 0, 0, 0])
            .unwrap(); // wrong magic
        conn.send_datagram([0x10, 0x02, 0x00, 0x00, 0, 0, 0, 0, 0, 0, 0, 0])
            .unwrap(); // 0 pointers

        // Reliable DOWN over control bidi.
        let down = vec![0x10, 0x00, 0x00, 0x01, 1, 0, 100, 0, 200, 0, 0, 0];
        write_control_frame(&mut c_send, MSG_TYPE_TOUCH_BINARY, &down)
            .await
            .unwrap();

        // 20 unreliable MOVE datagrams while measuring loopback latency.
        let move_count = 20usize;
        let mut tx_times = Vec::with_capacity(move_count);
        for i in 0..move_count {
            let x = (1000 + i as u16 * 100).to_le_bytes();
            let y = (2000 + i as u16 * 50).to_le_bytes();
            let dgram = [0x10, 0x02, 0x00, 0x01, 1, 0, x[0], x[1], y[0], y[1], 0, 0];
            tx_times.push(Instant::now());
            conn.send_datagram(dgram).unwrap();
            tokio::time::sleep(Duration::from_millis(1)).await;
        }

        let expected_total = 1 + move_count;
        for _ in 0..100 {
            if cb.touches.lock().unwrap().len() >= expected_total {
                break;
            }
            tokio::time::sleep(Duration::from_millis(2)).await;
        }

        assert!(cb.errors.lock().unwrap().is_empty());
        let touches = cb.touches.lock().unwrap().clone();
        assert_eq!(
            touches.len(),
            expected_total,
            "expected 1 reliable + {move_count} datagram touches (heartbeats/malformed filtered)"
        );
        assert!(touches.iter().any(|t| t == &down));
        let dgram_moves: Vec<&Vec<u8>> = touches.iter().filter(|t| t[1] == 0x02).collect();
        assert_eq!(dgram_moves.len(), move_count);

        let rx_times = cb.touch_rx_times.lock().unwrap().clone();
        let mut latencies_us: Vec<u128> = tx_times
            .iter()
            .zip(rx_times.iter().skip(1))
            .map(|(tx, rx)| rx.saturating_duration_since(*tx).as_micros())
            .collect();
        latencies_us.sort_unstable();
        let p50_us = latencies_us[latencies_us.len() / 2];
        assert!(
            p50_us < 20_000,
            "datagram touch loopback p50 latency too high: {p50_us} us"
        );

        conn.close(VarInt::from_u32(0), b"done");
        server.stop_async().await;
    }

    /// Switching options via `set_options` applies to each subsequent client across all three
    /// congestion modes, both queue capacities, and datagram touch off vs on without restart.
    #[tokio::test]
    async fn switched_options_count_from_the_next_connection_on() {
        let cb = Arc::new(TestCallbacks::new());
        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        let server =
            TesmapsServer::start_on_handle(tokio::runtime::Handle::current(), params, cb.clone())
                .unwrap();
        let client = build_client_endpoint(server.active_epoch());
        let url = format!("https://127.0.0.1:{}/wt", server.local_addr().port());

        let cases = [
            NetworkOptions {
                congestion_mode: CongestionMode::Cubic,
                long_queue: false,
                datagram_touch: false,
            },
            NetworkOptions {
                congestion_mode: CongestionMode::Bbr,
                long_queue: true,
                datagram_touch: true,
            },
            NetworkOptions {
                congestion_mode: CongestionMode::Hotspot,
                long_queue: true,
                datagram_touch: false,
            },
            NetworkOptions {
                congestion_mode: CongestionMode::Cubic,
                long_queue: false,
                datagram_touch: true,
            },
        ];

        for opts in cases {
            server.set_options(opts);
            assert_eq!(server.options(), opts);
            tokio::time::sleep(Duration::from_millis(50)).await;

            let touches_before = cb.touches.lock().unwrap().len();
            let page = client.connect(&url).await.unwrap();
            tokio::time::sleep(Duration::from_millis(50)).await;

            let session = server
                .shared
                .active_session
                .read()
                .unwrap()
                .clone()
                .unwrap();
            let quic_conn = session.connection.quic_connection();
            let is_hotspot = LinkState::of(quic_conn).has_probes();
            let is_bbr = quic_conn
                .congestion_state()
                .into_any()
                .downcast::<TesmapsBbr>()
                .is_ok();
            match opts.congestion_mode {
                CongestionMode::Cubic => {
                    assert!(!is_hotspot && !is_bbr, "expected Cubic for {opts:?}");
                }
                CongestionMode::Bbr => {
                    assert!(is_bbr && !is_hotspot, "expected TesmapsBbr for {opts:?}");
                }
                CongestionMode::Hotspot => {
                    assert!(is_hotspot && !is_bbr, "expected Hotspot for {opts:?}");
                }
            }

            assert_eq!(
                session.video_queue.capacity(),
                if opts.long_queue {
                    LONG_VIDEO_QUEUE_CAPACITY
                } else {
                    SHORT_VIDEO_QUEUE_CAPACITY
                }
            );

            // Verify datagram touch gating + heartbeat tolerance on this connection.
            page.send_datagram([0x00]).unwrap();
            page.send_datagram([0x10, 0x02, 0x00, 0x01, 1, 0, 50, 0, 60, 0, 0, 0])
                .unwrap();
            tokio::time::sleep(Duration::from_millis(40)).await;
            let touches_delta = cb.touches.lock().unwrap().len() - touches_before;
            assert_eq!(
                touches_delta,
                usize::from(opts.datagram_touch),
                "unexpected datagram touch dispatch for {opts:?}"
            );

            // Without a page reading the video stream, pushing an oversized frame fills QUIC
            // and the first refused delta proves the exact queue capacity (60 vs 180).
            session.video_queue.push(vec![0; 40_000_000], true);
            tokio::time::sleep(Duration::from_millis(50)).await;
            let accepted = (0..300)
                .take_while(|_| server.send_video(vec![0; 10], false))
                .count();
            assert_eq!(
                accepted,
                if opts.long_queue {
                    LONG_VIDEO_QUEUE_CAPACITY
                } else {
                    SHORT_VIDEO_QUEUE_CAPACITY
                },
                "unexpected queue capacity for {opts:?}"
            );

            page.close(VarInt::from_u32(0), b"done");
            tokio::time::sleep(Duration::from_millis(40)).await;
        }
        server.stop_async().await;
    }

    #[tokio::test]
    async fn a_connection_attempt_in_a_new_epoch_loads_its_certificate() {
        let epoch = tesmaps_cert::current_epoch();
        let clock = Arc::new(AtomicU64::new(epoch));
        let server_clock = Arc::clone(&clock);
        let params = ServerParams {
            epoch_provider: Some(Arc::new(move || server_clock.load(Ordering::SeqCst))),
            ..ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap()
        };
        let handle = tokio::runtime::Handle::current();
        let server =
            TesmapsServer::start_on_handle(handle, params, Arc::new(TestCallbacks::new())).unwrap();

        clock.store(epoch + 1, Ordering::SeqCst);
        let next = generate_cert("TESMAPS1", epoch + 1, Ipv4Addr::LOCALHOST).unwrap();
        let config = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes([Sha256Digest::new(next.sha256_hash)])
            .build();
        let url = format!("https://127.0.0.1:{}/wt", server.local_addr().port());
        let page = Endpoint::client(config).unwrap();
        page.connect(&url).await.unwrap_err();
        let error = page.connect(&url).await.unwrap_err();

        // The rotated certificate is refused only because its future epoch has not begun yet.
        assert!(format!("{error:?}").contains("NotValidYet"), "{error:?}");
        server.stop_async().await;
    }

    #[tokio::test]
    async fn on_video_delivered_exact_once_across_all_congestion_modes() {
        for mode in [
            CongestionMode::Cubic,
            CongestionMode::Bbr,
            CongestionMode::Hotspot,
        ] {
            let cb = Arc::new(TestCallbacks::new());
            let params =
                ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
            let options = NetworkOptions {
                congestion_mode: mode,
                long_queue: false,
                datagram_touch: false,
            };
            let server = TesmapsServer::start_on_handle_with_options(
                tokio::runtime::Handle::current(),
                params,
                options,
                cb.clone(),
            )
            .expect("start server");
            let client_ep = build_client_endpoint(server.active_epoch());
            let conn = client_ep
                .connect(format!("https://127.0.0.1:{}/wt", server.local_addr().port()))
                .await
                .unwrap();
            let mut v_recv = conn.accept_uni().await.unwrap();

            // Send 3 raw frames via send_video and 3 pooled pre-framed frames via send_video_with.
            for i in 0..6u8 {
                let payload = vec![0xA0 + i; 4096];
                if i % 2 == 0 {
                    assert!(server.send_video(payload, i == 0));
                } else {
                    assert!(server.send_video_with(payload.len(), false, |dst| {
                        dst.copy_from_slice(&payload);
                        true
                    }));
                }
            }

            for i in 0..6u8 {
                let mut len_buf = [0u8; 4];
                v_recv.read_exact(&mut len_buf).await.unwrap();
                let vlen = u32::from_le_bytes(len_buf) as usize;
                assert_eq!(vlen, 4096);
                let mut got = vec![0u8; vlen];
                v_recv.read_exact(&mut got).await.unwrap();
                assert!(got.iter().all(|&b| b == 0xA0 + i));
            }

            for _ in 0..100 {
                if cb.delivered.load(Ordering::SeqCst) >= 6 {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
            assert_eq!(
                cb.delivered.load(Ordering::SeqCst),
                6,
                "mode {mode:?} must report 6 frames exactly once"
            );

            conn.close(VarInt::from_u32(0), b"done");
            tokio::time::sleep(Duration::from_millis(40)).await;
            assert_eq!(cb.delivered.load(Ordering::SeqCst), 6);
            server.stop_async().await;
        }
    }

    #[tokio::test]
    async fn send_video_with_pooled_prefixed_matches_wire_contract() {
        let cb = Arc::new(TestCallbacks::new());
        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        let server =
            TesmapsServer::start_on_handle(tokio::runtime::Handle::current(), params, cb.clone())
                .expect("start server");

        // Disconnected call must skip `fill` entirely and return false.
        let mut fill_called = false;
        assert!(!server.send_video_with(16, true, |_| {
            fill_called = true;
            true
        }));
        assert!(!fill_called);

        let port = server.local_addr().port();
        let client_ep = build_client_endpoint(server.active_epoch());
        let conn = client_ep
            .connect(format!("https://127.0.0.1:{port}/wt"))
            .await
            .unwrap();
        let mut v_recv = conn.accept_uni().await.unwrap();

        let frames: Vec<Vec<u8>> = (0..5u8)
            .map(|i| {
                let mut f = vec![0x01, u8::from(i == 0), i, 0];
                f.extend(std::iter::repeat_n(0xA0 + i, 1024 + (i as usize) * 128));
                f
            })
            .collect();

        for (i, frame) in frames.iter().enumerate() {
            assert!(server.send_video_with(frame.len(), i == 0, |dst| {
                dst.copy_from_slice(frame);
                true
            }));
        }

        for expected in &frames {
            let mut len_buf = [0u8; 4];
            v_recv.read_exact(&mut len_buf).await.unwrap();
            let vlen = u32::from_le_bytes(len_buf) as usize;
            assert_eq!(vlen, expected.len());
            let mut got = vec![0u8; vlen];
            v_recv.read_exact(&mut got).await.unwrap();
            assert_eq!(&got, expected);
        }

        for _ in 0..100 {
            if cb.delivered.load(Ordering::SeqCst) >= 5 {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert_eq!(cb.delivered.load(Ordering::SeqCst), 5);
        assert_eq!(server.dropped_video_frames(), 0);
        conn.close(VarInt::from_u32(0), b"done");
        server.stop_async().await;
    }

    #[test]
    fn owned_runtime_start_stop_immediate_restart_same_port() {
        let cb1 = Arc::new(TestCallbacks::new());
        let params1 = ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1")
            .expect("params");
        let server1 = TesmapsServer::start_owned(params1, cb1).expect("start 1");
        let bound_port = server1.local_addr().port();
        server1.stop();

        // Immediately re-bind the exact same port to verify clean UDP socket release.
        let cb2 = Arc::new(TestCallbacks::new());
        let params2 = ServerParams::from_strings(
            "127.0.0.1",
            i32::from(bound_port),
            "TESMAPS1".into(),
            "127.0.0.1",
        )
        .expect("params2");
        let server2 = TesmapsServer::start_owned(params2, cb2).expect("restart same port");
        assert_eq!(server2.local_addr().port(), bound_port);
        server2.stop();
    }

    #[test]
    fn tuned_udp_socket_and_all_transport_configs_build_cleanly() {
        let sock = bind_tuned_udp_socket(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0))
            .expect("tuned UDP socket binds on localhost");
        assert!(sock.local_addr().unwrap().port() > 0);
        for mode in [
            CongestionMode::Cubic,
            CongestionMode::Bbr,
            CongestionMode::Hotspot,
        ] {
            let _transport = build_transport_config(mode);
        }
    }

    #[tokio::test]
    async fn sustained_bbr_video_load_keeps_ping_and_datagram_touch_responsive() {
        struct EchoCallbacks {
            server: Mutex<Option<Arc<TesmapsServer>>>,
            touches: AtomicUsize,
            delivered: AtomicU32,
            touch_rx_times: Mutex<Vec<Instant>>,
        }
        impl ServerCallbacks for EchoCallbacks {
            fn on_client_connected(&self, _: &str) {}
            fn on_client_disconnected(&self, _: &str) {}
            fn on_control_message(&self, json_utf8: &[u8]) {
                if let Some(srv) = self.server.lock().unwrap().as_ref() {
                    let _ = srv.send_control(json_utf8.to_vec());
                }
            }
            fn on_touch_event(&self, _: &[u8]) {
                self.touch_rx_times.lock().unwrap().push(Instant::now());
                self.touches.fetch_add(1, Ordering::Relaxed);
            }
            fn on_server_error(&self, msg: &str) {
                panic!("unexpected server error: {msg}");
            }
            fn on_video_delivered(&self, frames: u32) {
                self.delivered.fetch_add(frames, Ordering::SeqCst);
            }
        }

        let cb = Arc::new(EchoCallbacks {
            server: Mutex::new(None),
            touches: AtomicUsize::new(0),
            delivered: AtomicU32::new(0),
            touch_rx_times: Mutex::new(Vec::new()),
        });
        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        let options = NetworkOptions {
            congestion_mode: CongestionMode::Bbr,
            long_queue: false,
            datagram_touch: true,
        };
        let server = Arc::new(
            TesmapsServer::start_on_handle_with_options(
                tokio::runtime::Handle::current(),
                params,
                options,
                cb.clone(),
            )
            .expect("start server"),
        );
        *cb.server.lock().unwrap() = Some(Arc::clone(&server));
        let port = server.local_addr().port();

        let client_ep = build_client_endpoint(server.active_epoch());
        let conn = client_ep
            .connect(format!("https://127.0.0.1:{port}/wt"))
            .await
            .unwrap();

        let (mut ctrl_send, mut ctrl_recv) = conn.open_bi().await.unwrap().await.unwrap();
        let mut video_recv = conn.accept_uni().await.unwrap();

        let total_frames = 300usize;
        let frame_size = 64 * 1024usize;
        let in_flight = Arc::new(AtomicUsize::new(0));
        let received_frames = Arc::new(AtomicUsize::new(0));
        let in_flight_rx = Arc::clone(&in_flight);
        let received_rx = Arc::clone(&received_frames);

        let rx_task = tokio::spawn(async move {
            let mut len_buf = [0u8; 4];
            let mut buf = vec![0u8; frame_size];
            for _ in 0..total_frames {
                video_recv.read_exact(&mut len_buf).await.unwrap();
                let len = u32::from_le_bytes(len_buf) as usize;
                assert_eq!(len, frame_size);
                video_recv.read_exact(&mut buf).await.unwrap();
                in_flight_rx.fetch_sub(1, Ordering::Relaxed);
                received_rx.fetch_add(1, Ordering::Relaxed);
            }
        });

        let srv_prod = Arc::clone(&server);
        let in_flight_tx = Arc::clone(&in_flight);
        let prod_task = tokio::spawn(async move {
            let template = vec![0x5Au8; frame_size];
            for i in 0..total_frames {
                while in_flight_tx.load(Ordering::Relaxed) >= 24 {
                    tokio::task::yield_now().await;
                }
                assert!(srv_prod.send_video_with(frame_size, i % 60 == 0, |dst| {
                    dst.copy_from_slice(&template);
                    dst[0] = 0x01;
                    true
                }));
                in_flight_tx.fetch_add(1, Ordering::Relaxed);
            }
        });

        while received_frames.load(Ordering::Relaxed) < 100 {
            tokio::task::yield_now().await;
        }

        let ping_payload = br#"{"type":"ping","seq":99}"#;
        let touch_dgram = [0x10u8, 0x02, 0x00, 0x01, 1, 0, 0, 128, 0, 64, 0, 0];
        let mut ping_rtts_us = Vec::with_capacity(20);

        for _ in 0..20 {
            let t0 = Instant::now();
            write_control_frame(&mut ctrl_send, MSG_TYPE_CONTROL_JSON, ping_payload)
                .await
                .unwrap();
            let reply = read_control_frame(&mut ctrl_recv).await.unwrap();
            assert!(reply.is_some());
            ping_rtts_us.push(t0.elapsed().as_micros());
            conn.send_datagram(touch_dgram).unwrap();
        }

        prod_task.await.unwrap();
        rx_task.await.unwrap();

        for _ in 0..100 {
            if cb.touches.load(Ordering::Relaxed) >= 20
                && cb.delivered.load(Ordering::SeqCst) >= total_frames as u32
            {
                break;
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert_eq!(cb.touches.load(Ordering::Relaxed), 20);
        assert_eq!(cb.delivered.load(Ordering::SeqCst), total_frames as u32);
        assert_eq!(server.dropped_video_frames(), 0);

        ping_rtts_us.sort_unstable();
        let ping_p50_us = ping_rtts_us[ping_rtts_us.len() / 2];
        assert!(
            ping_p50_us < 20_000,
            "mid-stream ping p50 too high under video blast: {ping_p50_us} us"
        );

        conn.close(VarInt::from_u32(0), b"done");
        server.stop_async().await;
    }
}
