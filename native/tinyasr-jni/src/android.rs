//! JNI entrypoints for `dev.abotmaker.ramblerenhancements.RamblerTinyAsrNative`.
//!
//! Handles are raw heap pointers owned by the single worker thread in Java.
//! Every call is wrapped in `catch_unwind` so Rust panics never abort the Gboard process.

use std::panic::{AssertUnwindSafe, catch_unwind};

#[cfg(not(panic = "unwind"))]
compile_error!(
    "tinyasr_rambler JNI bridge requires panic = \"unwind\" so catch_unwind can convert Rust panics into Java exceptions instead of aborting Gboard"
);

use jni::JNIEnv;
use jni::objects::{JClass, JFloatArray, JObjectArray, JString};
use jni::sys::{jboolean, jfloat, jint, jlong, jobject, jstring};

use crate::{Detector, Dictation, Engine, engine_version};

fn guard<T>(env: &mut JNIEnv, fallback: T, f: impl FnOnce(&mut JNIEnv) -> Result<T, String>) -> T {
    let err = match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(Ok(value)) => return value,
        Ok(Err(message)) => message,
        Err(_) => "tinyasr native engine crashed".to_string(),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalStateException", err);
    }
    fallback
}

fn read_string(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s).map(Into::into).map_err(|e| e.to_string())
}

fn read_strings(env: &mut JNIEnv, arr: &JObjectArray) -> Result<Vec<String>, String> {
    if arr.is_null() {
        return Ok(Vec::new());
    }
    let len = env.get_array_length(arr).map_err(|e| e.to_string())?;
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for i in 0..len {
        let elem = env.get_object_array_element(arr, i).map_err(|e| e.to_string())?;
        if !elem.is_null() {
            let jstr = JString::from(elem);
            let s = read_string(env, &jstr);
            let _ = env.delete_local_ref(jstr);
            out.push(s?);
        }
    }
    Ok(out)
}

fn read_floats(env: &mut JNIEnv, arr: &JFloatArray, n: jint) -> Result<Vec<f32>, String> {
    let len = n.max(0) as usize;
    let mut buf = vec![0.0f32; len];
    if len > 0 {
        env.get_float_array_region(arr, 0, &mut buf)
            .map_err(|e| e.to_string())?;
    }
    Ok(buf)
}

fn write_string(env: &mut JNIEnv, s: &str) -> Result<jstring, String> {
    env.new_string(s)
        .map(|j| j.into_raw())
        .map_err(|e| e.to_string())
}

fn box_handle<T>(value: T) -> jlong {
    Box::into_raw(Box::new(value)) as jlong
}

/// # Safety
/// `handle` must be 0 or a live handle created by `box_handle::<T>`.
unsafe fn borrow_handle<'a, T>(handle: jlong) -> Result<&'a mut T, String> {
    unsafe { (handle as *mut T).as_mut() }
        .ok_or_else(|| "tinyasr handle used after free".to_string())
}

/// # Safety
/// `handle` must be 0 or a live handle created by `box_handle::<T>`, never used again.
unsafe fn take_handle<T>(handle: jlong) -> Option<Box<T>> {
    if handle == 0 {
        None
    } else {
        Some(unsafe { Box::from_raw(handle as *mut T) })
    }
}

/// Pins the worker thread to big/prime cores so TinyASR worker pool threads inherit fast affinity.
fn pin_to_big_cores() -> usize {
    let caps: Vec<u32> = (0..64)
        .map_while(|i| {
            std::fs::read_to_string(format!("/sys/devices/system/cpu/cpu{i}/cpu_capacity")).ok()
        })
        .map(|s| s.trim().parse().unwrap_or(0))
        .collect();
    let max = caps.iter().copied().max().unwrap_or(0);
    if max == 0 {
        return 1;
    }
    unsafe {
        let mut set: libc::cpu_set_t = std::mem::zeroed();
        let mut big = 0;
        for (i, &cap) in caps.iter().enumerate() {
            if cap * 10 >= max * 9 {
                libc::CPU_SET(i, &mut set);
                big += 1;
            }
        }
        if libc::sched_setaffinity(0, std::mem::size_of_val(&set), &set) == 0 {
            big.max(1)
        } else {
            1
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_version(
    _: JNIEnv,
    _: JClass,
) -> jint {
    engine_version() as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_pinThread(
    _: JNIEnv,
    _: JClass,
) -> jint {
    pin_to_big_cores() as jint
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_load(
    mut env: JNIEnv,
    _: JClass,
    asr: JString,
    vad: JString,
    para: JString,
    threads: jint,
) -> jlong {
    guard(&mut env, 0, |env| {
        let asr_path = read_string(env, &asr)?;
        let vad_path = read_string(env, &vad)?;
        let para_path = if para.is_null() {
            None
        } else {
            Some(read_string(env, &para)?)
        };
        Engine::load(&asr_path, &vad_path, para_path.as_deref(), threads.max(1) as usize)
            .map(box_handle)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_free(
    _: JNIEnv,
    _: JClass,
    engine: jlong,
) {
    drop(unsafe { take_handle::<Engine>(engine) });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_start(
    mut env: JNIEnv,
    _: JClass,
    engine: jlong,
    lang: JString,
    words: JObjectArray,
    beam: jint,
    live: jboolean,
) -> jlong {
    guard(&mut env, 0, |env| {
        let lang_code = read_string(env, &lang)?;
        let vocab = read_strings(env, &words)?;
        unsafe { borrow_handle::<Engine>(engine) }?
            .dictate(&lang_code, &vocab, beam.max(1) as usize, live != 0)
            .map(box_handle)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_push(
    mut env: JNIEnv,
    _: JClass,
    dictation: jlong,
    pcm: JFloatArray,
    n: jint,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let samples = read_floats(env, &pcm, n)?;
        let d = unsafe { borrow_handle::<Dictation>(dictation) }?;
        d.push(&samples);
        write_string(env, &d.preview())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_finish(
    mut env: JNIEnv,
    _: JClass,
    dictation: jlong,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let d = unsafe { take_handle::<Dictation>(dictation) }
            .ok_or_else(|| "tinyasr dictation used after free".to_string())?;
        write_string(env, &d.finish())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_cancel(
    _: JNIEnv,
    _: JClass,
    dictation: jlong,
) {
    drop(unsafe { take_handle::<Dictation>(dictation) });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_loadDetector(
    mut env: JNIEnv,
    _: JClass,
    model: JString,
    vad: JString,
    threads: jint,
) -> jlong {
    guard(&mut env, 0, |env| {
        let model_path = read_string(env, &model)?;
        let vad_path = read_string(env, &vad)?;
        Detector::load(&model_path, &vad_path, threads.max(1) as usize).map(box_handle)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_freeDetector(
    _: JNIEnv,
    _: JClass,
    detector: jlong,
) {
    drop(unsafe { take_handle::<Detector>(detector) });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_abotmaker_ramblerenhancements_RamblerTinyAsrNative_detect(
    mut env: JNIEnv,
    _: JClass,
    detector: jlong,
    pcm: JFloatArray,
    n: jint,
    candidates: JObjectArray,
    prob_out: JFloatArray,
) -> jobject {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let samples = read_floats(env, &pcm, n)?;
        let cand_owned = read_strings(env, &candidates)?;
        let cand_refs: Vec<&str> = cand_owned.iter().map(String::as_str).collect();
        match unsafe { borrow_handle::<Detector>(detector) }?.detect(&samples, &cand_refs) {
            Some((lang, prob)) => {
                if !prob_out.is_null() {
                    env.set_float_array_region(&prob_out, 0, &[prob as jfloat])
                        .map_err(|e| e.to_string())?;
                }
                write_string(env, &lang)
            }
            None => Ok(std::ptr::null_mut()),
        }
    })
}
