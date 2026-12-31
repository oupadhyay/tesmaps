//! JNI bridge exporting the `WebTransportBridge` native methods for Android (`libtesmaps_wt.so`).
//!
//! Combines a read-optimized `RwLock<Vec>` handle table, zero-copy pooled `GetByteArrayRegion`
//! video slices, cached `JMethodID` callback dispatch over daemon-attached network threads, and
//! live `nativeSetOptions` updates preserved across server restarts.

use crate::cert_info_json;
use crate::server::{CongestionMode, NetworkOptions, ServerCallbacks, ServerParams, TesmapsServer};
use jni::objects::{GlobalRef, JByteArray, JMethodID, JObject, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jboolean, jbyte, jint, jlong, jstring, jvalue, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};

/// Low-contention handle table for active [`TesmapsServer`] instances.
///
/// Android runs at most 1-2 server instances concurrently, so a small `RwLock<Vec<...>>` avoids
/// both exclusive Mutex serialization on 60 Hz hot sends and per-lookup hashing overhead.
struct HandleRegistry {
    next_id: AtomicI64,
    servers: RwLock<Vec<(i64, Arc<TesmapsServer>)>>,
}

impl HandleRegistry {
    fn new() -> Self {
        Self {
            next_id: AtomicI64::new(1),
            servers: RwLock::new(Vec::with_capacity(4)),
        }
    }

    fn insert(&self, server: Arc<TesmapsServer>) -> i64 {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let mut guard = self.servers.write().unwrap_or_else(|e| e.into_inner());
        guard.push((id, server));
        id
    }

    #[inline]
    fn get(&self, id: i64) -> Option<Arc<TesmapsServer>> {
        if id <= 0 {
            return None;
        }
        let guard = self.servers.read().unwrap_or_else(|e| e.into_inner());
        guard
            .iter()
            .find_map(|(k, v)| if *k == id { Some(Arc::clone(v)) } else { None })
    }

    fn all(&self) -> Vec<Arc<TesmapsServer>> {
        let guard = self.servers.read().unwrap_or_else(|e| e.into_inner());
        guard.iter().map(|(_, v)| Arc::clone(v)).collect()
    }

    fn remove(&self, id: i64) -> Option<Arc<TesmapsServer>> {
        if id <= 0 {
            return None;
        }
        let mut guard = self.servers.write().unwrap_or_else(|e| e.into_inner());
        let pos = guard.iter().position(|(k, _)| *k == id)?;
        Some(guard.swap_remove(pos).1)
    }
}

/// Last [`NetworkOptions`] chosen by the app; applied to all running servers and any future start.
static OPTIONS: Mutex<NetworkOptions> = Mutex::new(NetworkOptions {
    congestion_mode: CongestionMode::Cubic,
    long_queue: false,
    datagram_touch: false,
});

fn registry() -> &'static HandleRegistry {
    static REG: OnceLock<HandleRegistry> = OnceLock::new();
    REG.get_or_init(HandleRegistry::new)
}

/// Registers `server` and reconciles it against the latest global `OPTIONS` under the `OPTIONS`
/// lock, closing any TOCTOU window between reading initial options and registry insertion while
/// guaranteeing that a concurrent `apply_global_options` cannot be overwritten with stale state.
fn register_server(reg: &HandleRegistry, server: Arc<TesmapsServer>) -> i64 {
    let id = reg.insert(Arc::clone(&server));
    let guard = OPTIONS.lock().unwrap_or_else(|e| e.into_inner());
    server.set_options(*guard);
    id
}

/// Updates the global [`NetworkOptions`] and propagates them to every live server in `reg`.
fn apply_global_options(reg: &HandleRegistry, options: NetworkOptions) {
    let mut guard = OPTIONS.lock().unwrap_or_else(|e| e.into_inner());
    *guard = options;
    for server in reg.all() {
        server.set_options(options);
    }
}

fn current_global_options() -> NetworkOptions {
    *OPTIONS.lock().unwrap_or_else(|e| e.into_inner())
}

/// Validates slice bounds `(offset, length)` against a Java byte array length without overflow.
#[inline]
fn validate_slice_bounds(array_len: i32, offset: i32, length: i32) -> Option<(usize, usize)> {
    if array_len < 0 || offset < 0 || length < 0 {
        return None;
    }
    let arr = array_len as usize;
    let off = offset as usize;
    let len = length as usize;
    let end = off.checked_add(len)?;
    if end > arr {
        return None;
    }
    Some((off, len))
}

/// Cached `NativeCallback` method IDs looked up once at `nativeStart` to eliminate per-call
/// reflective lookups on 60 Hz delivery and touch callbacks.
struct Methods {
    client_connected: JMethodID,
    client_disconnected: JMethodID,
    control_message: JMethodID,
    touch_event: JMethodID,
    server_error: JMethodID,
    video_delivered: JMethodID,
}

impl Methods {
    fn of(env: &mut JNIEnv<'_>, callback: &JObject<'_>) -> jni::errors::Result<Self> {
        const STRING: &str = "(Ljava/lang/String;)V";
        const BYTES: &str = "([B)V";
        let class = env.get_object_class(callback)?;
        let mut find = |name: &str, signature: &str| env.get_method_id(&class, name, signature);
        Ok(Self {
            client_connected: find("onClientConnected", STRING)?,
            client_disconnected: find("onClientDisconnected", STRING)?,
            control_message: find("onControlMessage", BYTES)?,
            touch_event: find("onTouchEvent", BYTES)?,
            server_error: find("onServerError", STRING)?,
            video_delivered: find("onVideoDelivered", "(I)V")?,
        })
    }
}

struct JniCallbacks {
    jvm: JavaVM,
    /// Keeps the Java callback object and its class loaded so `methods` stay valid.
    callback: GlobalRef,
    methods: Methods,
}

impl JniCallbacks {
    /// Attaches the calling network thread as a JVM daemon once (avoiding attach/detach churn on
    /// every 60 Hz callback) and restores the `tesmaps-wt` kernel thread name overwritten by ART.
    fn with_env(&self, call: impl FnOnce(&mut JNIEnv<'_>) -> jni::errors::Result<()>) {
        let Ok(mut env) = self.jvm.attach_current_thread_as_daemon() else {
            return;
        };
        keep_thread_name();
        if let Err(e) = call(&mut env) {
            tracing::warn!("JNI callback failed: {e}");
        }
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
    }

    fn call(
        &self,
        env: &mut JNIEnv<'_>,
        method: JMethodID,
        argument: jvalue,
    ) -> jni::errors::Result<()> {
        // SAFETY: `Methods::of` resolved each method on `self.callback`'s class, and every caller
        // passes the exact single argument matching its JNI signature.
        unsafe {
            env.call_method_unchecked(
                &self.callback,
                method,
                ReturnType::Primitive(Primitive::Void),
                &[argument],
            )
        }
        .map(|_| ())
    }

    fn call_string(&self, method: JMethodID, value: &str) {
        self.with_env(|env| {
            env.with_local_frame(4, |env| {
                let argument = env.new_string(value)?;
                self.call(env, method, JValue::Object(&argument).as_jni())
            })
        });
    }

    fn call_bytes(&self, method: JMethodID, bytes: &[u8]) {
        self.with_env(|env| {
            env.with_local_frame(4, |env| {
                let argument = env.byte_array_from_slice(bytes)?;
                self.call(env, method, JValue::Object(&argument).as_jni())
            })
        });
    }
}

impl ServerCallbacks for JniCallbacks {
    fn on_client_connected(&self, remote_addr: &str) {
        self.call_string(self.methods.client_connected, remote_addr);
    }

    fn on_client_disconnected(&self, reason: &str) {
        self.call_string(self.methods.client_disconnected, reason);
    }

    fn on_control_message(&self, json_utf8: &[u8]) {
        self.call_bytes(self.methods.control_message, json_utf8);
    }

    fn on_touch_event(&self, touch_bytes: &[u8]) {
        self.call_bytes(self.methods.touch_event, touch_bytes);
    }

    fn on_server_error(&self, message: &str) {
        self.call_string(self.methods.server_error, message);
    }

    fn on_video_delivered(&self, frames: u32) {
        let argument = JValue::Int(frames.try_into().unwrap_or(jint::MAX)).as_jni();
        self.with_env(|env| self.call(env, self.methods.video_delivered, argument));
    }
}

/// Restores `/proc/self/task/*/comm` to `"tesmaps-wt"` after ART renames newly attached daemon
/// threads to `"Thread-N"`, so ADPF hints and CPU telemetry keep finding the network thread.
// Android uses OS-key TLS fallback, where `const { ... }` inside `thread_local!` still expands
// through a helper closure that trips clippy::missing_const_for_thread_local.
#[cfg_attr(target_os = "android", allow(clippy::missing_const_for_thread_local))]
fn keep_thread_name() {
    #[cfg(target_os = "android")]
    {
        thread_local!(static NAMED: std::cell::Cell<bool> = const { std::cell::Cell::new(false) });
        let is_ours = std::thread::current().name() == Some(crate::server::THREAD_NAME);
        if is_ours && !NAMED.replace(true) {
            // SAFETY: NUL-terminated static C string; PR_SET_NAME only updates the calling thread.
            unsafe {
                let _ = libc::prctl(
                    libc::PR_SET_NAME,
                    c"tesmaps-wt".as_ptr() as libc::c_ulong,
                    0usize,
                    0usize,
                    0usize,
                );
            }
        }
    }
}

/// Copies a Java byte array into an owned `Vec<u8>` without pre-zeroing the buffer.
fn read_bytes(env: &JNIEnv<'_>, array: &JByteArray<'_>) -> jni::errors::Result<Vec<u8>> {
    let length = env.get_array_length(array)?;
    if length <= 0 {
        return Ok(Vec::new());
    }
    let mut bytes: Vec<u8> = Vec::with_capacity(length as usize);
    let raw = env.get_raw();
    // SAFETY: `bytes` has capacity for `length` bytes and JNI writes `[0..length)` in bounds.
    unsafe {
        let get = (**raw)
            .GetByteArrayRegion
            .ok_or(jni::errors::Error::JNIEnvMethodNotFound(
                "GetByteArrayRegion",
            ))?;
        get(raw, array.as_raw(), 0, length, bytes.as_mut_ptr().cast());
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return Err(jni::errors::Error::JavaException);
        }
        bytes.set_len(length as usize);
    }
    Ok(bytes)
}

fn read_jstring(env: &mut JNIEnv<'_>, s: &JString<'_>) -> Result<String, String> {
    env.get_string(s)
        .map(|js| js.into())
        .map_err(|e| format!("failed to read JNI String: {e}"))
}

fn notify_error_direct(env: &mut JNIEnv<'_>, callback: &JObject<'_>, msg: &str) {
    if callback.is_null() {
        return;
    }
    let _ = env.with_local_frame(8, |env| -> jni::errors::Result<()> {
        let jmsg = env.new_string(msg)?;
        let arg = JObject::from(jmsg);
        let _ = env.call_method(
            callback,
            "onServerError",
            "(Ljava/lang/String;)V",
            &[JValue::Object(&arg)],
        );
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
        }
        Ok(())
    });
}

/// Copies `length` bytes from Java `buffer` starting at `offset` directly into a recycled,
/// pre-framed `[4B len LE][payload]` buffer owned by the active session's VideoQueue.
fn send_video_region<'local>(
    env: &JNIEnv<'local>,
    handle: jlong,
    buffer: &JByteArray<'local>,
    offset: jint,
    length: jint,
    is_keyframe: jboolean,
) -> jboolean {
    if buffer.is_null() || offset < 0 || length < 0 {
        return JNI_FALSE;
    }
    let Some(server) = registry().get(handle) else {
        return JNI_FALSE;
    };
    if !server.has_active_session() {
        return JNI_FALSE;
    }
    let Ok(array_len) = env.get_array_length(buffer) else {
        let _ = env.exception_clear();
        return JNI_FALSE;
    };
    let Some((_off_usize, len_usize)) = validate_slice_bounds(array_len, offset, length) else {
        return JNI_FALSE;
    };

    let sent = server.send_video_with(len_usize, is_keyframe != JNI_FALSE, |dst| {
        if dst.is_empty() {
            return true;
        }
        // SAFETY: `dst` is an initialized `&mut [u8]` of length `len_usize`; `jbyte` (`i8`) has
        // identical size (1) and alignment (1) with no invalid bit patterns.
        let dst_i8 =
            unsafe { std::slice::from_raw_parts_mut(dst.as_mut_ptr() as *mut jbyte, dst.len()) };
        match env.get_byte_array_region(buffer, offset, dst_i8) {
            Ok(()) => true,
            Err(_) => {
                let _ = env.exception_clear();
                false
            }
        }
    });

    if sent {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeStart<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    bind_ip: JString<'local>,
    port: jint,
    secret: JString<'local>,
    virtual_ip: JString<'local>,
    callback: JObject<'local>,
) -> jlong {
    let result = catch_unwind(AssertUnwindSafe(|| -> jlong {
        if callback.is_null() {
            return 0;
        }
        let bind_ip_str = match read_jstring(&mut env, &bind_ip) {
            Ok(v) => v,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e);
                return 0;
            }
        };
        let secret_str = match read_jstring(&mut env, &secret) {
            Ok(v) => v,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e);
                return 0;
            }
        };
        let virtual_ip_str = match read_jstring(&mut env, &virtual_ip) {
            Ok(v) => v,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e);
                return 0;
            }
        };

        let jvm = match env.get_java_vm() {
            Ok(vm) => vm,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &format!("get_java_vm failed: {e}"));
                return 0;
            }
        };
        let global_cb = match env.new_global_ref(&callback) {
            Ok(g) => g,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &format!("new_global_ref failed: {e}"));
                return 0;
            }
        };
        let methods = match Methods::of(&mut env, &callback) {
            Ok(m) => m,
            Err(e) => {
                let _ = env.exception_clear();
                notify_error_direct(&mut env, &callback, &format!("callback method missing: {e}"));
                return 0;
            }
        };

        let params = match ServerParams::from_strings(&bind_ip_str, port, secret_str, &virtual_ip_str)
        {
            Ok(p) => p,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e.to_string());
                return 0;
            }
        };

        let options = current_global_options();
        let callbacks: Arc<dyn ServerCallbacks> = Arc::new(JniCallbacks {
            jvm,
            callback: global_cb,
            methods,
        });

        match TesmapsServer::start_owned_with_options(params, options, callbacks) {
            Ok(server) => register_server(registry(), Arc::new(server)) as jlong,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e.to_string());
                0
            }
        }
    }));

    result.unwrap_or(0)
}

/// Applies behavioral QUIC options to all running servers (for subsequent connections) and stores
/// them globally for any server started later.
#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeSetOptions<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    congestion_mode: jint,
    long_queue: jboolean,
    datagram_touch: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let options = NetworkOptions {
            congestion_mode: CongestionMode::from_code(congestion_mode),
            long_queue: long_queue != JNI_FALSE,
            datagram_touch: datagram_touch != JNI_FALSE,
        };
        apply_global_options(registry(), options);
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeStop<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(server) = registry().remove(handle) {
            server.stop();
        }
    }));
}

#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeSendVideo<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    frame_bytes: JByteArray<'local>,
    is_keyframe: jboolean,
) -> jboolean {
    let result = catch_unwind(AssertUnwindSafe(|| -> jboolean {
        if frame_bytes.is_null() {
            return JNI_FALSE;
        }
        let Ok(len) = env.get_array_length(&frame_bytes) else {
            let _ = env.exception_clear();
            return JNI_FALSE;
        };
        send_video_region(&env, handle, &frame_bytes, 0, len, is_keyframe)
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeSendVideoSlice<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    buffer: JByteArray<'local>,
    offset: jint,
    length: jint,
    is_keyframe: jboolean,
) -> jboolean {
    let result = catch_unwind(AssertUnwindSafe(|| -> jboolean {
        send_video_region(&env, handle, &buffer, offset, length, is_keyframe)
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeSendAudio<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    frame_bytes: JByteArray<'local>,
) -> jboolean {
    let result = catch_unwind(AssertUnwindSafe(|| -> jboolean {
        if frame_bytes.is_null() {
            return JNI_FALSE;
        }
        let Some(server) = registry().get(handle) else {
            return JNI_FALSE;
        };
        if !server.has_active_session() {
            return JNI_FALSE;
        }
        let Ok(bytes) = read_bytes(&env, &frame_bytes) else {
            let _ = env.exception_clear();
            return JNI_FALSE;
        };
        if server.send_audio(bytes) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeSendControl<'local>(
    env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    json_utf8: JByteArray<'local>,
) -> jboolean {
    let result = catch_unwind(AssertUnwindSafe(|| -> jboolean {
        if json_utf8.is_null() {
            return JNI_FALSE;
        }
        let Some(server) = registry().get(handle) else {
            return JNI_FALSE;
        };
        if !server.has_active_session() {
            return JNI_FALSE;
        }
        let Ok(bytes) = read_bytes(&env, &json_utf8) else {
            let _ = env.exception_clear();
            return JNI_FALSE;
        };
        if server.send_control(bytes) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }));
    result.unwrap_or(JNI_FALSE)
}

#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeGetCertInfoJson<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    secret: JString<'local>,
    virtual_ip: JString<'local>,
) -> jstring {
    let result = catch_unwind(AssertUnwindSafe(|| -> jstring {
        let secret_str = read_jstring(&mut env, &secret).unwrap_or_default();
        let virtual_ip_str = read_jstring(&mut env, &virtual_ip).unwrap_or_default();
        let json = cert_info_json(&secret_str, &virtual_ip_str);
        match env.new_string(json) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }));
    result.unwrap_or(std::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;

    struct NoopCallbacks;
    impl ServerCallbacks for NoopCallbacks {
        fn on_client_connected(&self, _: &str) {}
        fn on_client_disconnected(&self, _: &str) {}
        fn on_control_message(&self, _: &[u8]) {}
        fn on_touch_event(&self, _: &[u8]) {}
        fn on_server_error(&self, _: &str) {}
    }

    #[test]
    fn slice_bounds_validation_checks_negatives_and_overflow() {
        assert_eq!(validate_slice_bounds(100, 0, 100), Some((0, 100)));
        assert_eq!(validate_slice_bounds(100, 16, 84), Some((16, 84)));
        assert_eq!(validate_slice_bounds(100, 100, 0), Some((100, 0)));
        assert_eq!(validate_slice_bounds(0, 0, 0), Some((0, 0)));

        // Out of bounds
        assert_eq!(validate_slice_bounds(100, 16, 85), None);
        assert_eq!(validate_slice_bounds(100, 101, 0), None);
        // Negatives
        assert_eq!(validate_slice_bounds(-1, 0, 0), None);
        assert_eq!(validate_slice_bounds(100, -1, 10), None);
        assert_eq!(validate_slice_bounds(100, 0, -5), None);
        // i32::MAX overflow guard
        assert_eq!(validate_slice_bounds(100, i32::MAX, 10), None);
        assert_eq!(validate_slice_bounds(i32::MAX, i32::MAX, i32::MAX), None);
    }

    static TEST_OPTIONS_LOCK: Mutex<()> = Mutex::new(());

    #[test]
    fn handle_registry_lookup_all_and_global_options_propagation() {
        let _guard = TEST_OPTIONS_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let reg = HandleRegistry::new();
        assert!(reg.get(0).is_none());
        assert!(reg.get(-5).is_none());
        assert!(reg.get(1).is_none());
        assert!(reg.all().is_empty());
        assert!(reg.remove(0).is_none());

        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        let server = Arc::new(TesmapsServer::start_owned(params, Arc::new(NoopCallbacks)).unwrap());
        let id = reg.insert(Arc::clone(&server));
        assert_eq!(reg.all().len(), 1);
        assert!(reg.get(id).is_some());

        let updated = NetworkOptions {
            congestion_mode: CongestionMode::Hotspot,
            long_queue: true,
            datagram_touch: true,
        };
        apply_global_options(&reg, updated);
        assert_eq!(current_global_options(), updated);
        assert_eq!(server.options(), updated);

        // Restore 0.4.1 default so global OPTIONS does not leak across tests.
        apply_global_options(&reg, NetworkOptions::default());
        assert_eq!(current_global_options(), NetworkOptions::default());
        assert_eq!(server.options(), NetworkOptions::default());

        let removed = reg.remove(id).unwrap();
        removed.stop();
        assert!(reg.all().is_empty());
    }

    #[test]
    fn register_server_reconciles_options_updated_during_startup() {
        let _guard = TEST_OPTIONS_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let reg = HandleRegistry::new();
        // Server starts with stale Cubic options while global OPTIONS changes to Bbr before insert.
        let initial_options = NetworkOptions::default();
        let params =
            ServerParams::from_strings("127.0.0.1", 0, "TESMAPS1".into(), "127.0.0.1").unwrap();
        let server = Arc::new(
            TesmapsServer::start_owned_with_options(
                params,
                initial_options,
                Arc::new(NoopCallbacks),
            )
            .unwrap(),
        );

        let raced_options = NetworkOptions {
            congestion_mode: CongestionMode::Bbr,
            long_queue: true,
            datagram_touch: true,
        };
        // Concurrent nativeSetOptions runs before `server` is inserted into `reg`.
        apply_global_options(&reg, raced_options);
        assert_eq!(server.options(), initial_options);

        // `register_server` inserts `server` and reconciles it to `raced_options`.
        let id = register_server(&reg, Arc::clone(&server));
        assert_eq!(server.options(), raced_options);

        // Restore global default so subsequent tests stay isolated.
        apply_global_options(&reg, NetworkOptions::default());
        let removed = reg.remove(id).unwrap();
        removed.stop();
    }
}
