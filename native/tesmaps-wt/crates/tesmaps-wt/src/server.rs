use crate::link::{transport_config, LinkState, PROBE};
use crate::video::send_video;
use crate::video_queue::{VideoQueue, SHORT_VIDEO_QUEUE_CAPACITY, VIDEO_QUEUE_CAPACITY};
use crate::wire::{
    read_control_frame, write_control_frame, MSG_TYPE_AUDIO_PCM, MSG_TYPE_CONTROL_JSON,
    MSG_TYPE_TOUCH_BINARY,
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
use wtransport::{Connection, Endpoint, Identity, ServerConfig, VarInt};

pub const THREAD_NAME: &str = "tesmaps-wt";
const CONTROL_CHANNEL_CAP: usize = 64;
const AUDIO_CHANNEL_CAP: usize = 32;
/// Each check wakes the phone, also without a client. The certificate changes every 13 days, and a connection attempt
/// checks too, so the first page of a new epoch gets in at its second attempt.
const DEFAULT_ROLLOVER_CHECK_INTERVAL: Duration = Duration::from_secs(600);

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
    /// [frames] more video frames have left the phone, or were given up after the queue had accepted them. Every
    /// frame for which `send_video` returned true is reported exactly once while its client is connected, so that
    /// the video source can wait for it. Called on a network thread: return quickly.
    fn on_video_delivered(&self, frames: u32) {
        let _ = frames;
    }
}

/// Changes since 0.4.1 that can be turned off, to compare them on the same drive. A connection keeps what it began with.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NetworkOptions {
    /// See [`crate::link`].
    pub tuned_link: bool,
    /// Room for 3 s of video instead of 1 s.
    pub long_queue: bool,
}

impl Default for NetworkOptions {
    fn default() -> Self {
        Self { tuned_link: true, long_queue: true }
    }
}

pub struct ServerParams {
    pub bind_ip: IpAddr,
    pub port: u16,
    pub secret: String,
    pub virtual_ip: Ipv4Addr,
    pub epoch_provider: Option<Arc<dyn Fn() -> u64 + Send + Sync>>,
    pub rollover_check_interval: Duration,
    pub options: NetworkOptions,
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
            options: NetworkOptions::default(),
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
    /// Starts the server with its own Tokio runtime and one network thread.
    /// Intended for Android JNI and synchronous callers.
    pub fn start_owned(
        params: ServerParams,
        callbacks: Arc<dyn ServerCallbacks>,
    ) -> Result<Self, ServerError> {
        let runtime = RuntimeBuilder::new_multi_thread()
            // A second thread only adds wake-ups: each packet and each frame touches the same connection.
            .worker_threads(1)
            .thread_name(THREAD_NAME)
            .enable_all()
            .on_thread_start(raise_thread_priority)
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
        let wt_config = build_wt_server_config(bind_addr, identity, params.options);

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
            options: watch::Sender::new(params.options),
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

    /// For the next connection. The current one goes on as it is.
    pub fn set_options(&self, options: NetworkOptions) {
        self.shared.options.send_if_modified(|current| std::mem::replace(current, options) != options);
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
        let session = match self.shared.active_session.read() {
            Ok(g) => g.clone(),
            Err(poisoned) => poisoned.into_inner().clone(),
        };
        match session {
            Some(s) => s.video_queue.push(frame_bytes, is_keyframe),
            None => false,
        }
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
                let _ = rt.block_on(async {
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

/// These threads send the video, so they go before other work. -8 is Android's "urgent display".
fn raise_thread_priority() {
    #[cfg(target_os = "android")]
    // SAFETY: a plain system call. 0 means the calling thread.
    if unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, -8) } != 0 {
        tracing::warn!("cannot raise the priority of a network thread");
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

fn build_wt_server_config(bind_addr: SocketAddr, identity: Identity, options: NetworkOptions) -> ServerConfig {
    let mut config = ServerConfig::builder()
        .with_bind_address(bind_addr)
        .with_identity(identity)
        .build();
    config
        .quic_config_mut()
        .transport_config(Arc::new(transport_config(options.tuned_link)));
    config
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
    let mut options = shared.options.subscribe();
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
            Ok(()) = options.changed() => {
                load_certificate(&endpoint, bind_addr, &secret, virtual_ip, shared.active_epoch.load(Ordering::Relaxed), &shared, &*callbacks);
            }
            _ = rollover_tick.tick() => {
                rotate_certificate(&endpoint, bind_addr, &secret, virtual_ip, epoch_provider(), &shared, &*callbacks);
            }
            incoming = endpoint.accept() => {
                rotate_certificate(&endpoint, bind_addr, &secret, virtual_ip, epoch_provider(), &shared, &*callbacks);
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

/// Loads the certificate of `epoch` if the server still uses that of another one. Open connections stay.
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
        load_certificate(endpoint, bind_addr, secret, virtual_ip, epoch, shared, callbacks);
    }
}

/// Gives new connections the certificate of `epoch` and the current options.
fn load_certificate(
    endpoint: &Endpoint<endpoint_side::Server>,
    bind_addr: SocketAddr,
    secret: &str,
    virtual_ip: Ipv4Addr,
    epoch: u64,
    shared: &SharedState,
    callbacks: &dyn ServerCallbacks,
) {
    let options = *shared.options.borrow();
    let loaded = generate_cert(secret, epoch, virtual_ip)
        .map_err(ServerError::from)
        .and_then(|cert| identity_from_cert(&cert))
        .map_err(|e| e.to_string())
        .and_then(|identity| {
            endpoint
                .reload_config(build_wt_server_config(bind_addr, identity, options), false)
                .map_err(|e| e.to_string())
        });
    match loaded {
        Ok(()) => {
            shared.active_epoch.store(epoch, Ordering::Relaxed);
            tracing::info!(epoch, virtual_ip = %virtual_ip, ?options, "loaded the WebTransport certificate and options");
        }
        Err(e) => {
            let msg = format!("cannot load the certificate of epoch {epoch}: {e}");
            tracing::error!("{msg}");
            callbacks.on_server_error(&msg);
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

    let session_id = shared.next_session_id.fetch_add(1, Ordering::Relaxed);
    let (control_tx, control_rx) = mpsc::channel::<Vec<u8>>(CONTROL_CHANNEL_CAP);
    let (audio_tx, audio_rx) = mpsc::channel::<Vec<u8>>(AUDIO_CHANNEL_CAP);
    let capacity = if shared.options.borrow().long_queue { VIDEO_QUEUE_CAPACITY } else { SHORT_VIDEO_QUEUE_CAPACITY };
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

    // Task A: Server -> Client Video Unidirectional Stream.
    let video_task = tokio::spawn(run_video_stream(
        Arc::clone(&connection),
        Arc::clone(&video_queue),
        Arc::clone(&callbacks),
    ));

    // Task B: Client-opened Control Bidirectional Stream (JSON 0x01, Audio 0x02, Touch 0x10).
    let ctrl_conn = Arc::clone(&connection);
    let ctrl_callbacks = Arc::clone(&callbacks);
    let ctrl_cancel_rx = cancel_rx.clone();
    let ctrl_task = tokio::spawn(async move {
        run_control_bidi_stream(ctrl_conn, control_rx, audio_rx, ctrl_callbacks, ctrl_cancel_rx)
            .await;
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
) {
    let stream = match connection.open_uni().await {
        Ok(opening) => opening.await.map_err(|e| e.to_string()),
        Err(e) => Err(e.to_string()),
    };
    let mut stream = match stream {
        Ok(stream) => stream,
        Err(e) => {
            tracing::debug!("cannot open the video stream: {e}");
            return;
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

    // Prioritize Control + Audio above Video Uni stream.
    ctrl_send.set_priority(10);

    let mut reader_cancel = cancel_rx.clone();
    let reader_callbacks = Arc::clone(&callbacks);
    let reader = tokio::spawn(async move {
        loop {
            tokio::select! {
                biased;
                res = reader_cancel.changed() => {
                    if res.is_err() || *reader_cancel.borrow() {
                        break;
                    }
                }
                frame = read_control_frame(&mut ctrl_recv) => {
                    match frame {
                        Ok(Some((MSG_TYPE_CONTROL_JSON, payload))) => {
                            reader_callbacks.on_control_message(&payload);
                        }
                        Ok(Some((MSG_TYPE_TOUCH_BINARY, payload))) => {
                            reader_callbacks.on_touch_event(&payload);
                        }
                        Ok(Some((other, _))) => {
                            tracing::warn!("ignoring unexpected inbound control msgType=0x{other:02x}");
                        }
                        Ok(None) => break,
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
                            if let Err(e) = write_control_frame(&mut ctrl_send, MSG_TYPE_CONTROL_JSON, &json).await {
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
                            if let Err(e) = write_control_frame(&mut ctrl_send, MSG_TYPE_AUDIO_PCM, &pcm).await {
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

/// The QUIC configuration of the phone and of a car that trusts it, for tests without a socket.
#[cfg(test)]
pub(crate) fn test_configs(
    phone: SocketAddr,
    transport: wtransport::quinn::TransportConfig,
) -> (wtransport::quinn::ServerConfig, wtransport::quinn::ClientConfig) {
    let certs = tesmaps_cert::generate_epoch_window("TESMAPS1", current_epoch(), Ipv4Addr::LOCALHOST).unwrap();
    let mut server = build_wt_server_config(phone, identity_from_cert(&certs[0]).unwrap(), NetworkOptions::default());
    server.quic_config_mut().transport_config(Arc::new(transport));
    let hashes = certs.iter().map(|c| wtransport::tls::Sha256Digest::new(c.sha256_hash));
    let client = wtransport::ClientConfig::builder()
        .with_bind_default()
        .with_server_certificate_hashes(hashes)
        .build();
    (server.quic_config().clone(), client.quic_config().clone())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;
    use std::sync::atomic::AtomicUsize;
    use wtransport::tls::Sha256Digest;
    use wtransport::ClientConfig;

    struct TestCallbacks {
        connected: AtomicUsize,
        disconnected: AtomicUsize,
        controls: Mutex<Vec<Vec<u8>>>,
        touches: Mutex<Vec<Vec<u8>>>,
        errors: Mutex<Vec<String>>,
    }

    impl TestCallbacks {
        fn new() -> Self {
            Self {
                connected: AtomicUsize::new(0),
                disconnected: AtomicUsize::new(0),
                controls: Mutex::new(Vec::new()),
                touches: Mutex::new(Vec::new()),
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
            options: NetworkOptions::default(),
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

        let video_frame = vec![0x01, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x80, 0x07, 0x38, 0x04, 0, 0, 0, 1, 0x67];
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

    /// A page that connects after the switch gets the other behaviour, and the server stays up.
    #[tokio::test]
    async fn switched_options_count_from_the_next_connection_on() {
        let params = ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".to_string(), "127.0.0.1").unwrap();
        let server =
            TesmapsServer::start_on_handle(tokio::runtime::Handle::current(), params, Arc::new(TestCallbacks::new())).unwrap();
        let certs = tesmaps_cert::generate_epoch_window("TESMAPS1", current_epoch(), Ipv4Addr::LOCALHOST).unwrap();
        let client = ClientConfig::builder()
            .with_bind_default()
            .with_server_certificate_hashes(certs.iter().map(|c| Sha256Digest::new(c.sha256_hash)))
            .build();
        let client = Endpoint::client(client).unwrap();
        let url = format!("https://127.0.0.1:{}/wt", server.local_addr().port());

        for tuned in [true, false, true] {
            server.set_options(NetworkOptions { tuned_link: tuned, long_queue: tuned });
            tokio::time::sleep(Duration::from_millis(50)).await;
            let page = client.connect(&url).await.unwrap();
            tokio::time::sleep(Duration::from_millis(50)).await;

            let session = server.shared.active_session.read().unwrap().clone().unwrap();
            assert_eq!(LinkState::of(session.connection.quic_connection()).has_probes(), tuned);
            // Without a page that reads, the first refused frame shows the size of the queue.
            session.video_queue.push(vec![0; 40_000_000], true);
            tokio::time::sleep(Duration::from_millis(50)).await;
            let accepted = (0..300).take_while(|_| server.send_video(vec![0; 10], false)).count();
            assert_eq!(accepted, if tuned { VIDEO_QUEUE_CAPACITY } else { SHORT_VIDEO_QUEUE_CAPACITY });
            page.close(VarInt::from_u32(0), b"done");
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
        let server = TesmapsServer::start_on_handle(handle, params, Arc::new(TestCallbacks::new())).unwrap();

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

        // The right certificate, which is refused only because its epoch has not really begun.
        assert!(format!("{error:?}").contains("NotValidYet"), "{error:?}");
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
}
