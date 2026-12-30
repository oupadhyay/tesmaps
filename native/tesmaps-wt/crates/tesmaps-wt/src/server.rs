//! WebTransport (HTTP/3 + QUIC) server for tesmaps with BBR congestion control,
//! low-latency UDP socket tuning, zero-copy pooled video streaming, and unreliable
//! datagram touch reception alongside the reliable control bidirectional stream.

use crate::bbr::TesmapsBbrConfig;
use crate::video_queue::{VideoQueue, VIDEO_QUEUE_CAPACITY};
use crate::wire::{
    is_valid_touch_datagram, write_control_frame_with_buf, write_video_frame_bytes,
    ControlFrameReader, MSG_TYPE_AUDIO_PCM, MSG_TYPE_CONTROL_JSON, MSG_TYPE_TOUCH_BINARY,
};
use bytes::BytesMut;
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

const CONTROL_CHANNEL_CAP: usize = 64;
const AUDIO_CHANNEL_CAP: usize = 32;
const DEFAULT_ROLLOVER_CHECK_INTERVAL: Duration = Duration::from_secs(30);

/// QUIC initial RTT estimate for Tesla cabin Wi-Fi (default 333ms is >20x too slow for loss/PTO).
const QUIC_INITIAL_RTT: Duration = Duration::from_millis(15);
const QUIC_IDLE_TIMEOUT: Duration = Duration::from_secs(20);
const QUIC_KEEP_ALIVE_INTERVAL: Duration = Duration::from_secs(5);
const QUIC_SEND_WINDOW_BYTES: u64 = 2 * 1024 * 1024;
const QUIC_STREAM_RECV_WINDOW_BYTES: u32 = 256 * 1024;
const QUIC_CONN_RECV_WINDOW_BYTES: u32 = 1024 * 1024;
const QUIC_DATAGRAM_BUFFER_BYTES: usize = 64 * 1024;

/// Preferred UDP socket send buffer sizes (fallback gracefully on OS caps like macOS maxsockbuf).
const UDP_SND_BUF_CANDIDATES: [usize; 3] = [1024 * 1024, 512 * 1024, 256 * 1024];
const UDP_RCV_BUF_BYTES: usize = 256 * 1024;
/// IP_TOS DSCP AF41 (34 << 2 = 0x88) maps to Wi-Fi WMM AC_VI (Video) priority.
const DSCP_AF41_TOS: u32 = 0x88;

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

pub trait ServerCallbacks: Send + Sync + 'static {
    fn on_client_connected(&self, remote_addr: &str);
    fn on_client_disconnected(&self, reason: &str);
    fn on_control_message(&self, json_utf8: &[u8]);
    fn on_touch_event(&self, touch_bytes: &[u8]);
    fn on_server_error(&self, message: &str);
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
}

pub struct TesmapsServer {
    local_addr: SocketAddr,
    shared: Arc<SharedState>,
    shutdown_tx: Mutex<Option<watch::Sender<bool>>>,
    done_rx: Mutex<Option<oneshot::Receiver<()>>>,
    owned_runtime: Mutex<Option<Runtime>>,
}

impl TesmapsServer {
    /// Starts the server with its own dedicated multi-threaded Tokio runtime.
    /// Intended for Android JNI and synchronous callers.
    pub fn start_owned(
        params: ServerParams,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        let runtime = RuntimeBuilder::new_multi_thread()
            .worker_threads(2)
            .thread_name("tesmaps-wt")
            .enable_all()
            .on_thread_start(configure_worker_thread)
            .build()
            .map_err(ServerError::Runtime)?;

        let handle = runtime.handle().clone();
        match Self::start_internal(handle, Some(runtime), params, callbacks) {
            Ok(server) => Ok(server),
            Err(e) => Err(e),
        }
    }

    /// Starts the server on an existing Tokio runtime (for async tests and desktop demo).
    pub fn start_on_handle(
        handle: RuntimeHandle,
        params: ServerParams,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        Self::start_internal(handle, None, params, callbacks)
    }

    fn start_internal(
        handle: RuntimeHandle,
        owned_runtime: Option<Runtime>,
        params: ServerParams,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        let epoch_provider: Arc<dyn Fn() -> u64 + Send + Sync> = params
            .epoch_provider
            .unwrap_or_else(|| Arc::new(current_epoch));

        let initial_epoch = epoch_provider();
        let initial_cert = generate_cert(&params.secret, initial_epoch, params.virtual_ip)?;
        let identity = identity_from_cert(&initial_cert)?;
        let bind_addr = SocketAddr::new(params.bind_ip, params.port);
        let udp_socket = bind_tuned_udp_socket(bind_addr).map_err(|source| ServerError::Bind {
            addr: bind_addr,
            source,
        })?;
        let wt_config = build_wt_server_config_with_socket(udp_socket, identity);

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
    /// delivery. If no client is connected, `fill` is never called.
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
            b"tesmaps-wt\0".as_ptr() as libc::c_ulong,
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

/// Builds the tuned QUIC transport config shared by initial startup and epoch-rollover reloads.
fn build_transport_config() -> quinn::TransportConfig {
    let mut transport = quinn::TransportConfig::default();

    // Low-latency BBR (fixes quinn-proto's startup 200ms ProbeRtt stall and batched-ACK BW bug)
    // avoids both CUBIC's 50% cwnd collapse on cabin Wi-Fi loss and megabyte bufferbloat.
    transport.congestion_controller_factory(Arc::new(TesmapsBbrConfig::default()));
    // Cabin Wi-Fi RTT is single-digit ms; 15ms gives >20x faster initial loss detection than 333ms.
    transport.initial_rtt(QUIC_INITIAL_RTT);
    // Bounded send window keeps video queuing tight while leaving headroom above client stream rwnd
    // so the high-priority Control+Audio stream is never starved by connection flow control.
    transport.send_window(QUIC_SEND_WINDOW_BYTES);
    transport.send_fairness(false);
    transport.stream_receive_window(quinn::VarInt::from_u32(QUIC_STREAM_RECV_WINDOW_BYTES));
    transport.receive_window(quinn::VarInt::from_u32(QUIC_CONN_RECV_WINDOW_BYTES));
    transport.datagram_receive_buffer_size(Some(QUIC_DATAGRAM_BUFFER_BYTES));
    transport.datagram_send_buffer_size(QUIC_DATAGRAM_BUFFER_BYTES);
    transport.max_idle_timeout(Some(
        QUIC_IDLE_TIMEOUT
            .try_into()
            .expect("20s is a valid QUIC idle timeout"),
    ));
    transport.keep_alive_interval(Some(QUIC_KEEP_ALIVE_INTERVAL));

    transport
}

/// Binds a UDP socket tuned for low-latency video streaming (large SO_SNDBUF/SO_RCVBUF and
/// best-effort DSCP AF41 / WMM AC_VI Video QoS marking).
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

    match bind_addr {
        SocketAddr::V4(_) => {
            let _ = socket.set_tos_v4(DSCP_AF41_TOS);
        }
        SocketAddr::V6(_) => {
            #[cfg(unix)]
            let _ = socket.set_tclass_v6(DSCP_AF41_TOS);
        }
    }

    socket.bind(&bind_addr.into())?;
    Ok(std::net::UdpSocket::from(socket))
}

fn build_wt_server_config_with_socket(
    udp_socket: std::net::UdpSocket,
    identity: Identity,
) -> ServerConfig {
    ServerConfig::builder()
        .with_bind_socket(udp_socket)
        .with_custom_transport(identity, build_transport_config())
        .build()
}

/// Builds a ServerConfig for `endpoint.reload_config(..., false)` without re-binding UDP.
fn build_wt_server_config_for_reload(bind_addr: SocketAddr, identity: Identity) -> ServerConfig {
    ServerConfig::builder()
        .with_bind_address(bind_addr)
        .with_custom_transport(identity, build_transport_config())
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
    shared: Arc<SharedState>,
    callbacks: Arc<dyn ServerCallbacks>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let mut loaded_epoch = shared.active_epoch.load(Ordering::Relaxed);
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
            _ = rollover_tick.tick() => {
                let now_epoch = epoch_provider();
                if now_epoch != loaded_epoch {
                    match generate_cert(&secret, now_epoch, virtual_ip)
                        .map_err(ServerError::from)
                        .and_then(|c| identity_from_cert(&c))
                    {
                        Ok(identity) => {
                            let new_cfg = build_wt_server_config_for_reload(bind_addr, identity);
                            match endpoint.reload_config(new_cfg, false) {
                                Ok(()) => {
                                    loaded_epoch = now_epoch;
                                    shared.active_epoch.store(now_epoch, Ordering::Relaxed);
                                    tracing::info!(
                                        epoch = now_epoch,
                                        virtual_ip = %virtual_ip,
                                        "rotated deterministic WebTransport certificate for new 13-day epoch"
                                    );
                                }
                                Err(e) => {
                                    let msg = format!("failed to reload TLS config on epoch rollover: {e}");
                                    tracing::error!("{msg}");
                                    callbacks.on_server_error(&msg);
                                }
                            }
                        }
                        Err(e) => {
                            let msg = format!("failed to generate rotated cert for epoch {now_epoch}: {e}");
                            tracing::error!("{msg}");
                            callbacks.on_server_error(&msg);
                        }
                    }
                }
            }
            incoming = endpoint.accept() => {
                let sess_shared = Arc::clone(&shared);
                let sess_callbacks = Arc::clone(&callbacks);
                let sess_shutdown = shutdown_rx.clone();
                tokio::spawn(async move {
                    handle_incoming_session(incoming, sess_shared, sess_callbacks, sess_shutdown).await;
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

    let session_id = shared.next_session_id.fetch_add(1, Ordering::Relaxed);
    let (control_tx, control_rx) = mpsc::channel::<Vec<u8>>(CONTROL_CHANNEL_CAP);
    let (audio_tx, audio_rx) = mpsc::channel::<Vec<u8>>(AUDIO_CHANNEL_CAP);
    let video_queue = Arc::new(VideoQueue::new(VIDEO_QUEUE_CAPACITY));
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

    // Task A: Server -> Client Video Unidirectional Stream.
    let video_conn = Arc::clone(&connection);
    let video_q = Arc::clone(&video_queue);
    let mut video_cancel_rx = cancel_rx.clone();
    let video_task = tokio::spawn(async move {
        let opening = match video_conn.open_uni().await {
            Ok(op) => op,
            Err(e) => {
                tracing::debug!("video open_uni failed: {e}");
                return;
            }
        };
        let mut video_send = match opening.await {
            Ok(s) => s,
            Err(e) => {
                tracing::debug!("video uni stream init failed: {e}");
                return;
            }
        };
        // Lower priority than Control+Audio stream so touch/ping/audio never stall behind IDR frames.
        video_send.set_priority(0);

        let mut header_slab = BytesMut::with_capacity(4096);
        loop {
            tokio::select! {
                biased;
                res = video_cancel_rx.changed() => {
                    if res.is_err() || *video_cancel_rx.borrow() {
                        break;
                    }
                }
                pkt = video_q.pop_bytes(&mut header_slab) => {
                    match pkt {
                        Some(frame) => {
                            if let Err(e) = write_video_frame_bytes(&mut video_send, frame).await {
                                tracing::debug!("video stream write ended: {e}");
                                break;
                            }
                            // Yield cooperatively via Tokio budget so video bursts cannot starve Control+Audio.
                            tokio::task::consume_budget().await;
                        }
                        None => break,
                    }
                }
            }
        }
        let _ = video_send.finish().await;
    });

    // Task B: Client-opened Control Bidirectional Stream (JSON 0x01, Audio 0x02, Touch 0x10).
    let ctrl_conn = Arc::clone(&connection);
    let ctrl_callbacks = Arc::clone(&callbacks);
    let ctrl_cancel_rx = cancel_rx.clone();
    let ctrl_task = tokio::spawn(async move {
        run_control_bidi_stream(ctrl_conn, control_rx, audio_rx, ctrl_callbacks, ctrl_cancel_rx)
            .await;
    });

    // Task C: Unreliable WebTransport Datagram Touch Receiver (0x10 MOVE events with zero HOL).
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
                            if is_valid_touch_datagram(bytes) {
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wire::{read_control_frame, write_control_frame};
    use std::net::Ipv4Addr;
    use std::sync::atomic::AtomicUsize;
    use std::time::Instant;
    use wtransport::tls::Sha256Digest;
    use wtransport::ClientConfig;

    struct TestCallbacks {
        connected: AtomicUsize,
        disconnected: AtomicUsize,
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

        // Build WebTransport client pinned strictly via serverCertificateHashes (3-epoch window).
        let ep0 = epoch_clock.load(Ordering::SeqCst);
        let certs = tesmaps_cert::generate_epoch_window("TESMAPS1", ep0, Ipv4Addr::LOCALHOST)
            .expect("window");
        let hashes: Vec<Sha256Digest> = certs
            .iter()
            .map(|c| Sha256Digest::new(c.sha256_hash))
            .collect();

        let client_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes(hashes)
            .build();
        let client_ep = Endpoint::client(client_cfg).expect("client endpoint");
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
    async fn datagram_touch_e2e_delivery_latency_and_filtering() {
        let cb = Arc::new(TestCallbacks::new());
        let params = ServerParams {
            bind_ip: IpAddr::V4(Ipv4Addr::LOCALHOST),
            port: 0,
            secret: "TESMAPS1".to_string(),
            virtual_ip: Ipv4Addr::LOCALHOST,
            epoch_provider: None,
            rollover_check_interval: Duration::from_secs(30),
        };
        let server =
            TesmapsServer::start_on_handle(tokio::runtime::Handle::current(), params, cb.clone())
                .expect("start server");
        let port = server.local_addr().port();

        let certs = tesmaps_cert::generate_epoch_window(
            "TESMAPS1",
            server.active_epoch(),
            Ipv4Addr::LOCALHOST,
        )
        .unwrap();
        let hashes: Vec<Sha256Digest> = certs
            .iter()
            .map(|c| Sha256Digest::new(c.sha256_hash))
            .collect();
        let client_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes(hashes)
            .build();
        let client_ep = Endpoint::client(client_cfg).unwrap();
        let conn = client_ep
            .connect(format!("https://127.0.0.1:{port}/wt"))
            .await
            .unwrap();

        // Open control bidi stream to prove reliable + datagram touches coexist cleanly.
        let (mut c_send, _c_recv) = conn.open_bi().await.unwrap().await.unwrap();
        let _v_recv = conn.accept_uni().await.unwrap();

        // Send malformed / non-touch datagrams: server must silently ignore them.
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

        // Wait briefly for all 1 + 20 valid touch events.
        let expected_total = 1 + move_count;
        for _ in 0..100 {
            if cb.touches.lock().unwrap().len() >= expected_total {
                break;
            }
            tokio::time::sleep(Duration::from_millis(2)).await;
        }

        let touches = cb.touches.lock().unwrap().clone();
        assert_eq!(
            touches.len(),
            expected_total,
            "expected 1 reliable + {move_count} datagram touches (malformed filtered)"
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

    #[tokio::test]
    async fn send_video_with_pooled_prefixed_matches_wire_contract() {
        let cb = Arc::new(TestCallbacks::new());
        let params = ServerParams {
            bind_ip: IpAddr::V4(Ipv4Addr::LOCALHOST),
            port: 0,
            secret: "TESMAPS1".to_string(),
            virtual_ip: Ipv4Addr::LOCALHOST,
            epoch_provider: None,
            rollover_check_interval: Duration::from_secs(30),
        };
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
        let certs = tesmaps_cert::generate_epoch_window(
            "TESMAPS1",
            server.active_epoch(),
            Ipv4Addr::LOCALHOST,
        )
        .unwrap();
        let hashes: Vec<Sha256Digest> = certs
            .iter()
            .map(|c| Sha256Digest::new(c.sha256_hash))
            .collect();
        let client_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes(hashes)
            .build();
        let client_ep = Endpoint::client(client_cfg).unwrap();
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
    fn tuned_udp_socket_and_transport_config_build_cleanly() {
        let sock = bind_tuned_udp_socket(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0))
            .expect("tuned UDP socket binds on localhost");
        assert!(sock.local_addr().unwrap().port() > 0);
        let _transport = build_transport_config();
    }

    #[tokio::test]
    async fn sustained_video_load_keeps_ping_and_datagram_touch_responsive() {
        struct EchoCallbacks {
            server: Mutex<Option<Arc<TesmapsServer>>>,
            touches: AtomicUsize,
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
        }

        let cb = Arc::new(EchoCallbacks {
            server: Mutex::new(None),
            touches: AtomicUsize::new(0),
            touch_rx_times: Mutex::new(Vec::new()),
        });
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

        let certs = tesmaps_cert::generate_epoch_window(
            "TESMAPS1",
            server.active_epoch(),
            Ipv4Addr::LOCALHOST,
        )
        .unwrap();
        let hashes: Vec<Sha256Digest> = certs
            .iter()
            .map(|c| Sha256Digest::new(c.sha256_hash))
            .collect();
        let client_cfg = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes(hashes)
            .build();
        let client_ep = Endpoint::client(client_cfg).unwrap();
        let conn = client_ep
            .connect(format!("https://127.0.0.1:{port}/wt"))
            .await
            .unwrap();

        let (mut ctrl_send, mut ctrl_recv) = conn.open_bi().await.unwrap().await.unwrap();
        let mut video_recv = conn.accept_uni().await.unwrap();

        // Blast 300 x 64KiB frames using pooled send_video_with and wait until 100 frames have
        // flowed through steady-state BBR before measuring mid-stream ping & datagram touch RTT.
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

        // Wait until steady-state video blast is well underway (100+ frames received).
        while received_frames.load(Ordering::Relaxed) < 100 {
            tokio::task::yield_now().await;
        }

        let ping_payload = br#"{"type":"ping","seq":99}"#;
        let touch_dgram = [0x10u8, 0x02, 0x00, 0x01, 1, 0, 0, 128, 0, 64, 0, 0];
        let mut ping_rtts_us = Vec::with_capacity(20);
        let mut dgram_tx_times = Vec::with_capacity(20);

        for _ in 0..20 {
            let t0 = Instant::now();
            write_control_frame(&mut ctrl_send, MSG_TYPE_CONTROL_JSON, ping_payload)
                .await
                .unwrap();
            let reply = read_control_frame(&mut ctrl_recv).await.unwrap();
            assert!(reply.is_some());
            ping_rtts_us.push(t0.elapsed().as_micros());

            dgram_tx_times.push(Instant::now());
            conn.send_datagram(touch_dgram).unwrap();
        }

        prod_task.await.unwrap();
        rx_task.await.unwrap();

        for _ in 0..50 {
            if cb.touches.load(Ordering::Relaxed) >= 20 {
                break;
            }
            tokio::time::sleep(Duration::from_millis(2)).await;
        }
        assert_eq!(cb.touches.load(Ordering::Relaxed), 20);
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
