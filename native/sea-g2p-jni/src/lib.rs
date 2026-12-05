//! JNI entry points for `com.inkspire.ebookreader.tts.vieneu.SeaG2p`.
//!
//! One handle holds the Vietnamese normalizer and the G2P engine, both reading the same `sea_g2p.bin` dictionary. A handle
//! is not thread-safe: the Kotlin side serializes calls on it. Rust panics are caught here, never unwound into the JVM, and
//! surface as a `RuntimeException`.

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jlong, jstring};
use jni::JNIEnv;
use sea_g2p_rs::g2p::G2PEngine;
use sea_g2p_rs::lang::vi::Normalizer;
use sea_g2p_rs::punc::apply_punc_norm;

struct Handle {
    normalizer: Normalizer,
    engine: G2PEngine,
}

fn throw(env: &mut JNIEnv, message: &str) {
    let _ = env.throw_new("java/lang/RuntimeException", message);
}

/// Runs `run` on the handle and the Java string, returning its result as a Java string, or null with an exception pending.
fn with_text(
    env: &mut JNIEnv,
    handle: jlong,
    text: &JString,
    what: &str,
    run: impl Fn(&Handle, &str) -> String,
) -> jstring {
    if handle == 0 {
        throw(env, &format!("{what}: the dictionary is closed"));
        return std::ptr::null_mut();
    }
    let input: String = match env.get_string(text) {
        Ok(input) => input.into(),
        Err(_) => {
            throw(env, &format!("{what}: cannot read the text"));
            return std::ptr::null_mut();
        }
    };
    let handle = unsafe { &*(handle as *const Handle) };
    let output = match catch_unwind(AssertUnwindSafe(|| run(handle, &input))) {
        Ok(output) => output,
        Err(_) => {
            throw(env, &format!("{what}: sea-g2p panicked"));
            return std::ptr::null_mut();
        }
    };
    match env.new_string(output) {
        Ok(output) => output.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_inkspire_ebookreader_tts_vieneu_SeaG2p_nativeOpen(
    mut env: JNIEnv,
    _class: JClass,
    dict_path: JString,
) -> jlong {
    let path: String = match env.get_string(&dict_path) {
        Ok(path) => path.into(),
        Err(_) => {
            throw(&mut env, "open: cannot read the dictionary path");
            return 0;
        }
    };
    let built = catch_unwind(AssertUnwindSafe(|| {
        let engine = G2PEngine::new(&path)?;
        Ok::<_, std::io::Error>(Handle { normalizer: Normalizer::new("vi", Some(&path)), engine })
    }));
    match built {
        Ok(Ok(handle)) => Box::into_raw(Box::new(handle)) as jlong,
        Ok(Err(error)) => {
            throw(&mut env, &format!("cannot open {path}: {error}"));
            0
        }
        Err(_) => {
            throw(&mut env, &format!("sea-g2p panicked while opening {path}"));
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_inkspire_ebookreader_tts_vieneu_SeaG2p_nativeClose(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        drop(unsafe { Box::from_raw(handle as *mut Handle) });
    }
}

#[no_mangle]
pub extern "system" fn Java_com_inkspire_ebookreader_tts_vieneu_SeaG2p_nativeNormalize(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
    punc_norm: jboolean,
) -> jstring {
    with_text(&mut env, handle, &text, "normalize", |h, input| {
        if input.is_empty() { String::new() } else { h.normalizer.normalize(input, punc_norm != 0) }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_inkspire_ebookreader_tts_vieneu_SeaG2p_nativePhonemize(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
    punc_norm: jboolean,
) -> jstring {
    with_text(&mut env, handle, &text, "phonemize", |h, input| {
        if input.is_empty() {
            String::new()
        } else {
            h.engine.phonemize(&h.normalizer.normalize(input, punc_norm != 0))
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_inkspire_ebookreader_tts_vieneu_SeaG2p_nativePuncNorm(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
) -> jstring {
    let input: String = match env.get_string(&text) {
        Ok(input) => input.into(),
        Err(_) => {
            throw(&mut env, "punc_norm: cannot read the text");
            return std::ptr::null_mut();
        }
    };
    match env.new_string(apply_punc_norm(&input)) {
        Ok(output) => output.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
