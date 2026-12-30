//! JNI bridge exporting the `WebTransportBridge` native methods for Android (`libtesmaps_wt.so`).
//! Uses a read-optimized `RwLock` handle table and zero-copy pooled `GetByteArrayRegion` slices.

use crate::cert_info_json;
use crate::server::{ServerCallbacks, ServerParams, TesmapsServer};
use jni::objects::{GlobalRef, JByteArray, JObject, JString, JValue};
use jni::sys::{jboolean, jbyte, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, OnceLock, RwLock};

/// Low-contention handle table for active [`TesmapsServer`] instances.
///
/// Android runs at most 1-2 server instances concurrently, so a small `RwLock<Vec<...>>` avoids
/// both exclusive Mutex serialization on 60Hz hot sends and per-lookup hashing overhead.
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

    fn remove(&self, id: i64) -> Option<Arc<TesmapsServer>> {
        if id <= 0 {
            return None;
        }
        let mut guard = self.servers.write().unwrap_or_else(|e| e.into_inner());
        let pos = guard.iter().position(|(k, _)| *k == id)?;
        Some(guard.swap_remove(pos).1)
    }
}

fn registry() -> &'static HandleRegistry {
    static REG: OnceLock<HandleRegistry> = OnceLock::new();
    REG.get_or_init(HandleRegistry::new)
}

/// Validates slice bounds `(offset, length)` against a Java byte array length without integer overflow.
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

struct JniCallbacks {
    jvm: JavaVM,
    callback: GlobalRef,
}

impl JniCallbacks {
    fn call_string_method(&self, method: &str, value: &str) {
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let jstr = env.new_string(value)?;
            let arg = JObject::from(jstr);
            let call_res = env.call_method(
                self.callback.as_obj(),
                method,
                "(Ljava/lang/String;)V",
                &[JValue::Object(&arg)],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            if let Err(e) = call_res {
                tracing::warn!(method, "JNI callback failed: {e}");
            }
            Ok(())
        });
    }

    fn call_bytes_method(&self, method: &str, bytes: &[u8]) {
        let Ok(mut env) = self.jvm.attach_current_thread() else {
            return;
        };
        let _ = env.with_local_frame(16, |env| -> jni::errors::Result<()> {
            let jarr = env.byte_array_from_slice(bytes)?;
            let arg = JObject::from(jarr);
            let call_res = env.call_method(
                self.callback.as_obj(),
                method,
                "([B)V",
                &[JValue::Object(&arg)],
            );
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
            if let Err(e) = call_res {
                tracing::warn!(method, "JNI callback failed: {e}");
            }
            Ok(())
        });
    }
}

impl ServerCallbacks for JniCallbacks {
    fn on_client_connected(&self, remote_addr: &str) {
        self.call_string_method("onClientConnected", remote_addr);
    }

    fn on_client_disconnected(&self, reason: &str) {
        self.call_string_method("onClientDisconnected", reason);
    }

    fn on_control_message(&self, json_utf8: &[u8]) {
        self.call_bytes_method("onControlMessage", json_utf8);
    }

    fn on_touch_event(&self, touch_bytes: &[u8]) {
        self.call_bytes_method("onTouchEvent", touch_bytes);
    }

    fn on_server_error(&self, message: &str) {
        self.call_string_method("onServerError", message);
    }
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

        let params = match ServerParams::from_strings(&bind_ip_str, port, secret_str, &virtual_ip_str)
        {
            Ok(p) => p,
            Err(e) => {
                notify_error_direct(&mut env, &callback, &e.to_string());
                return 0;
            }
        };

        let callbacks: Arc<dyn ServerCallbacks> = Arc::new(JniCallbacks {
            jvm,
            callback: global_cb,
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
        let Ok(bytes) = env.convert_byte_array(frame_bytes) else {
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
        let Ok(bytes) = env.convert_byte_array(json_utf8) else {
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

    #[test]
    fn handle_registry_lookup_and_removal() {
        let reg = HandleRegistry::new();
        assert!(reg.get(0).is_none());
        assert!(reg.get(-5).is_none());
        assert!(reg.get(1).is_none());
        assert!(reg.remove(0).is_none());
    }
}
