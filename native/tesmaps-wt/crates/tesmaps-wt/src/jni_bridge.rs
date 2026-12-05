use crate::cert_info_json;
use crate::server::{ServerCallbacks, ServerParams, TesmapsServer};
use jni::objects::{GlobalRef, JByteArray, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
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

    fn remove(&self, id: i64) -> Option<Arc<TesmapsServer>> {
        if id <= 0 {
            return None;
        }
        let mut guard = self.servers.lock().unwrap_or_else(|e| e.into_inner());
        guard.remove(&id)
    }
}

fn registry() -> &'static HandleRegistry {
    static REG: OnceLock<HandleRegistry> = OnceLock::new();
    REG.get_or_init(HandleRegistry::new)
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
        let Some(server) = registry().get(handle) else {
            return JNI_FALSE;
        };
        let Ok(bytes) = env.convert_byte_array(frame_bytes) else {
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
        let Ok(bytes) = env.convert_byte_array(frame_bytes) else {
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
        let Ok(bytes) = env.convert_byte_array(json_utf8) else {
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
