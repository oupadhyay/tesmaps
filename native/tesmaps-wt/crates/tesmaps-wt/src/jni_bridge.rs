//! JNI entry points of `WebTransportBridge.kt`, and the way back to its `NativeCallback`.

use crate::cert_info_json;
use crate::server::{NetworkOptions, ServerCallbacks, ServerParams, TesmapsServer};
use jni::objects::{GlobalRef, JByteArray, JMethodID, JObject, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jboolean, jint, jlong, jstring, jvalue, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use std::collections::HashMap;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

struct HandleRegistry {
    next_id: AtomicI64,
    servers: Mutex<HashMap<i64, Arc<TesmapsServer>>>,
}

impl HandleRegistry {
    fn new() -> Self {
        Self {
            next_id: AtomicI64::new(1),
            servers: Mutex::new(HashMap::new()),
        }
    }

    fn insert(&self, server: Arc<TesmapsServer>) -> i64 {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let mut guard = self.servers.lock().unwrap_or_else(|e| e.into_inner());
        guard.insert(id, server);
        id
    }

    fn get(&self, id: i64) -> Option<Arc<TesmapsServer>> {
        if id <= 0 {
            return None;
        }
        let guard = self.servers.lock().unwrap_or_else(|e| e.into_inner());
        guard.get(&id).cloned()
    }

    fn all(&self) -> Vec<Arc<TesmapsServer>> {
        self.servers.lock().unwrap_or_else(|e| e.into_inner()).values().cloned().collect()
    }

    fn remove(&self, id: i64) -> Option<Arc<TesmapsServer>> {
        if id <= 0 {
            return None;
        }
        let mut guard = self.servers.lock().unwrap_or_else(|e| e.into_inner());
        guard.remove(&id)
    }
}

/// What the app chose last. Kept here, so that it also counts for a server that starts later.
static OPTIONS: Mutex<Option<NetworkOptions>> = Mutex::new(None);

fn registry() -> &'static HandleRegistry {
    static REG: OnceLock<HandleRegistry> = OnceLock::new();
    REG.get_or_init(HandleRegistry::new)
}

/// The callback's methods, looked up once: by name it costs more than the call.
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
    /// Also keeps the class loaded, so that `methods` stay valid.
    callback: GlobalRef,
    methods: Methods,
}

impl JniCallbacks {
    /// Runs `call` with an environment for this thread. The network threads stay attached until they end, because
    /// attaching for each call costs more than the call. As daemons, they do not keep the process alive.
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

    fn call(&self, env: &mut JNIEnv<'_>, method: JMethodID, argument: jvalue) -> jni::errors::Result<()> {
        // SAFETY: `Methods::of` took the method from the class of this object, and each caller below passes the one
        // argument that its signature names.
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

/// Attaching renames a thread to "Thread-N". The app finds the network thread by name, for hints and CPU telemetry.
fn keep_thread_name() {
    #[cfg(target_os = "android")]
    {
        thread_local!(static NAMED: std::cell::Cell<bool> = const { std::cell::Cell::new(false) });
        let is_ours = std::thread::current().name() == Some(crate::server::THREAD_NAME);
        if is_ours && !NAMED.replace(true) {
            // SAFETY: the name is a C string, and the call only names the calling thread.
            unsafe { libc::prctl(libc::PR_SET_NAME, c"tesmaps-wt".as_ptr()) };
        }
    }
}

/// Copies a Java array, without filling the memory with zeroes first.
fn read_bytes(env: &JNIEnv<'_>, array: &JByteArray<'_>) -> jni::errors::Result<Vec<u8>> {
    let length = env.get_array_length(array)?;
    let mut bytes: Vec<u8> = Vec::with_capacity(length as usize);
    let raw = env.get_raw();
    // SAFETY: JNI writes `length` bytes into memory that has room for them. The range is the whole array, whose length
    // never changes, so it cannot throw.
    unsafe {
        let get = (**raw)
            .GetByteArrayRegion
            .ok_or(jni::errors::Error::JNIEnvMethodNotFound("GetByteArrayRegion"))?;
        get(raw, array.as_raw(), 0, length, bytes.as_mut_ptr().cast());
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
            Ok(methods) => methods,
            Err(e) => {
                let _ = env.exception_clear();
                notify_error_direct(&mut env, &callback, &format!("callback method missing: {e}"));
                return 0;
            }
        };

        let mut params = match ServerParams::from_strings(&bind_ip_str, port, secret_str, &virtual_ip_str)
        {
            Ok(p) => p,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e.to_string());
                return 0;
            }
        };

        params.options = OPTIONS.lock().unwrap_or_else(|e| e.into_inner()).unwrap_or_default();

        let callbacks: Arc<dyn ServerCallbacks> = Arc::new(JniCallbacks {
            jvm,
            callback: global_cb,
            methods,
        });

        match TesmapsServer::start_owned(params, callbacks) {
            Ok(server) => registry().insert(Arc::new(server)) as jlong,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e.to_string());
                0
            }
        }
    }));

    result.unwrap_or(0)
}

/// Counts for each connection that begins after it, on a running server too.
#[no_mangle]
pub extern "system" fn Java_com_tesmaps_net_WebTransportBridge_nativeSetOptions<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    tuned_link: jboolean,
    long_queue: jboolean,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let options = NetworkOptions { tuned_link: tuned_link != JNI_FALSE, long_queue: long_queue != JNI_FALSE };
        *OPTIONS.lock().unwrap_or_else(|e| e.into_inner()) = Some(options);
        for server in registry().all() {
            server.set_options(options);
        }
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
        let Some(server) = registry().get(handle) else {
            return JNI_FALSE;
        };
        let Ok(bytes) = read_bytes(&env, &frame_bytes) else {
            return JNI_FALSE;
        };
        if server.send_video(bytes, is_keyframe != JNI_FALSE) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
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
        let Ok(bytes) = read_bytes(&env, &frame_bytes) else {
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
        let Ok(bytes) = read_bytes(&env, &json_utf8) else {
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
