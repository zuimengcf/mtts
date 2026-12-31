//! mili-tts 的 JNI 适配层。
//!
//! 上游 `chibi_tts_ffi` 只导出 C ABI（`chibi_tts_create_mandarin` 等），
//! 没有 `Java_*` 符号。这里用 `jni` crate 做一层最薄的包装，
//! 把 Kotlin 侧的 `MiliNative` 调用直接转给上游 C ABI。
//!
//! Kotlin 侧：`com.mtts.app.engine.MiliNative`

use jni::objects::{JObject, JString};
use jni::sys::{jfloat, jint, jlong, jstring};
use jni::JNIEnv;
use std::ffi::CStr;
use std::os::raw::c_char;
use std::ptr;

use chibi_tts_ffi::ChibiTtsHandle;

/// 把上游 err_out（新分配的 C 字符串）读成 String 并释放。
unsafe fn take_err(err: *mut c_char) -> String {
    if err.is_null() {
        return String::new();
    }
    let s = CStr::from_ptr(err).to_string_lossy().into_owned();
    chibi_tts_ffi::chibi_tts_free_string(err);
    s
}

fn jstring_to_string(env: &mut JNIEnv, s: &JString) -> String {
    env.get_string(s)
        .map(String::from)
        .unwrap_or_default()
}

/// 创建中文（zh-l1-1）引擎句柄。
///
/// `ttsGgufPath` 必填（mili-tts-zh-*.gguf）；`yomiGgufPath` 可为空串/空指针，
/// 为空时走纯规则前端（无神经多音字）。返回 0 表示失败，错误信息用 [nativeLastError] 取。
#[no_mangle]
pub extern "system" fn Java_com_mtts_app_engine_MiliNative_nativeCreate<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    tts_gguf_path: JString<'local>,
    yomi_gguf_path: JString<'local>,
) -> jlong {
    let tts = jstring_to_string(&mut env, &tts_gguf_path);
    let yomi = jstring_to_string(&mut env, &yomi_gguf_path);
    if tts.is_empty() {
        return 0;
    }
    let c_tts = match std::ffi::CString::new(tts) {
        Ok(c) => c,
        Err(_) => return 0,
    };
    // 空串 → 传 null 指针，走 rule-only 前端
    let c_yomi = if yomi.is_empty() {
        None
    } else {
        std::ffi::CString::new(yomi).ok()
    };
    let yomi_ptr = c_yomi
        .as_ref()
        .map(|c| c.as_ptr())
        .unwrap_or(ptr::null());

    let mut err: *mut c_char = ptr::null_mut();
    let handle = unsafe {
        chibi_tts_ffi::chibi_tts_create_mandarin(c_tts.as_ptr(), yomi_ptr, &mut err)
    };
    if handle.is_null() {
        // 把错误串记到 thread-local last error 里（上游已经在 LAST_ERROR 里存了一份，
        // 这里只需保证 jni 侧不再访问已释放指针；直接丢弃即可）。
        let _ = unsafe { take_err(err) };
        return 0;
    }
    handle as jlong
}

/// 合成一段中文文本，返回 44 字节头 + PCM16 单声道 WAV 字节流。
///
/// 失败返回 null（错误信息用 [nativeLastError] 取）。成功时 caller 负责用返回的
/// byte[] 大小调用 [nativeFreeBuffer] —— 但这里直接拷贝成 Java byte[]，
/// 上游缓冲在函数内立即释放，Kotlin 侧无需再管生命周期。
#[no_mangle]
pub extern "system" fn Java_com_mtts_app_engine_MiliNative_nativeSynthesize<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
    text: JString<'local>,
    voice: JString<'local>,
    speed: jfloat,
    pitch_shift: jfloat,
    seed: jint,
) -> jni::sys::jbyteArray {
    if handle == 0 {
        return ptr::null_mut();
    }
    let text_s = jstring_to_string(&mut env, &text);
    let voice_s = jstring_to_string(&mut env, &voice);
    let c_text = match std::ffi::CString::new(text_s) {
        Ok(c) => c,
        Err(_) => return ptr::null_mut(),
    };
    let c_voice = if voice_s.is_empty() {
        None
    } else {
        std::ffi::CString::new(voice_s).ok()
    };
    let voice_ptr = c_voice.as_ref().map(|c| c.as_ptr()).unwrap_or(ptr::null());

    let mut out_buf: *mut u8 = ptr::null_mut();
    let mut out_len: usize = 0;
    let mut err: *mut c_char = ptr::null_mut();
    let rc = unsafe {
        chibi_tts_ffi::chibi_tts_synthesize_mandarin_wav(
            handle as *const ChibiTtsHandle,
            c_text.as_ptr(),
            voice_ptr,
            speed,
            pitch_shift,
            seed as u32,
            &mut out_buf,
            &mut out_len,
            &mut err,
        )
    };
    if rc != 0 || out_buf.is_null() || out_len == 0 {
        let _ = unsafe { take_err(err) };
        if !out_buf.is_null() && out_len > 0 {
            unsafe { chibi_tts_ffi::chibi_tts_free_buffer(out_buf, out_len) };
        }
        return ptr::null_mut();
    }
    let slice = unsafe { std::slice::from_raw_parts(out_buf, out_len) };
    let arr = match env.byte_array_from_slice(slice) {
        Ok(a) => a,
        Err(_) => {
            unsafe { chibi_tts_ffi::chibi_tts_free_buffer(out_buf, out_len) };
            return ptr::null_mut();
        }
    };
    unsafe { chibi_tts_ffi::chibi_tts_free_buffer(out_buf, out_len) };
    arr.as_raw()
}

/// 返回引擎支持的音色名（逗号分隔），如 "suqing,luchuan,linxi"。
#[no_mangle]
pub extern "system" fn Java_com_mtts_app_engine_MiliNative_nativeVoices<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jstring {
    if handle == 0 {
        return ptr::null_mut();
    }
    let csv_ptr = unsafe { chibi_tts_ffi::chibi_tts_voices_csv(handle as *const ChibiTtsHandle) };
    if csv_ptr.is_null() {
        return ptr::null_mut();
    }
    let csv = unsafe { CStr::from_ptr(csv_ptr) }
        .to_string_lossy()
        .into_owned();
    unsafe { chibi_tts_ffi::chibi_tts_free_string(csv_ptr) };
    match env.new_string(csv) {
        Ok(s) => s.as_raw(),
        Err(_) => ptr::null_mut(),
    }
}

/// 采样率（Hz），失败返回 0。
#[no_mangle]
pub extern "system" fn Java_com_mtts_app_engine_MiliNative_nativeSampleRate<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) -> jint {
    if handle == 0 {
        return 0;
    }
    unsafe { chibi_tts_ffi::chibi_tts_sample_rate(handle as *const ChibiTtsHandle) }
}

/// 释放引擎句柄。
#[no_mangle]
pub extern "system" fn Java_com_mtts_app_engine_MiliNative_nativeDestroy<'local>(
    _env: JNIEnv<'local>,
    _this: JObject<'local>,
    handle: jlong,
) {
    if handle == 0 {
        return;
    }
    unsafe { chibi_tts_ffi::chibi_tts_destroy(handle as *mut ChibiTtsHandle) };
}

/// 本线程最近一次失败的错误信息（没有则空串）。
#[no_mangle]
pub extern "system" fn Java_com_mtts_app_engine_MiliNative_nativeLastError<'local>(
    mut env: JNIEnv<'local>,
    _this: JObject<'local>,
) -> jstring {
    let p = unsafe { chibi_tts_ffi::chibi_tts_last_error() };
    let msg = if p.is_null() {
        String::new()
    } else {
        unsafe { CStr::from_ptr(p) }.to_string_lossy().into_owned()
    };
    match env.new_string(msg) {
        Ok(s) => s.as_raw(),
        Err(_) => ptr::null_mut(),
    }
}
