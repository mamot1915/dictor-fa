use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::sync::atomic::Ordering;

use jni::JNIEnv;
use jni::objects::{JClass, JFloatArray, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jstring};

use crate::asr;

fn s(env: &mut JNIEnv, v: &str) -> jstring {
    env.new_string(v).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}
fn get(env: &mut JNIEnv, j: &JString) -> String {
    env.get_string(j).map(|v| v.into()).unwrap_or_default()
}
/// Results are "OK:<text>" or "ERR:<message>" so Kotlin needs no exception plumbing.
fn wrap(env: &mut JNIEnv, f: impl FnOnce(&mut JNIEnv) -> Result<String, String>) -> jstring {
    let out = match catch_unwind(AssertUnwindSafe(|| f(env))) {
        Ok(Ok(t)) => format!("OK:{t}"),
        Ok(Err(e)) => format!("ERR:{e}"),
        Err(_) => "ERR:internal error".to_string(),
    };
    s(env, &out)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_ir_dictorfa_app_Native_loadModels<'l>(
    mut env: JNIEnv<'l>, _c: JClass<'l>, asr_path: JString<'l>, vad_path: JString<'l>, threads: jint,
) -> jstring {
    let (a, v) = (get(&mut env, &asr_path), get(&mut env, &vad_path));
    wrap(&mut env, |_| asr::init(&a, &v, threads.max(1) as usize).map(|_| String::new()))
}

/// mode: 0 = text, 1 = SRT subtitles. `cb.onProgress(int)` is called while it runs.
#[unsafe(no_mangle)]
pub extern "system" fn Java_ir_dictorfa_app_Native_transcribeFile<'l>(
    mut env: JNIEnv<'l>, _c: JClass<'l>, path: JString<'l>, lang: JString<'l>, srt: jboolean,
    low_cpu: jboolean, cb: JObject<'l>,
) -> jstring {
    let (p, l) = (get(&mut env, &path), get(&mut env, &lang));
    wrap(&mut env, |env| {
        let mut progress = |v: u32| {
            let _ = env.call_method(&cb, "onProgress", "(I)V", &[JValue::Int(v as jint)]);
        };
        match asr::transcribe_file(Path::new(&p), &l, low_cpu != 0, &mut progress)? {
            None => Err("cancelled".into()),
            Some(r) => Ok(if srt != 0 { asr::format_srt(&r.words) } else { r.text }),
        }
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_ir_dictorfa_app_Native_cancelFile<'l>(_e: JNIEnv<'l>, _c: JClass<'l>) {
    asr::CANCEL.store(true, Ordering::Release);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_ir_dictorfa_app_Native_liveStart<'l>(
    mut env: JNIEnv<'l>, _c: JClass<'l>, lang: JString<'l>, low_cpu: jboolean,
) -> jstring {
    let l = get(&mut env, &lang);
    wrap(&mut env, |_| asr::live_start(&l, low_cpu != 0).map(|_| String::new()))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_ir_dictorfa_app_Native_livePush<'l>(
    mut env: JNIEnv<'l>, _c: JClass<'l>, pcm: JFloatArray<'l>, len: jint,
) -> jstring {
    wrap(&mut env, |env| {
        let n = len.max(0) as usize;
        let mut buf = vec![0f32; n];
        env.get_float_array_region(&pcm, 0, &mut buf).map_err(|e| e.to_string())?;
        asr::live_push(&buf)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_ir_dictorfa_app_Native_liveFinish<'l>(mut env: JNIEnv<'l>, _c: JClass<'l>) -> jstring {
    wrap(&mut env, |_| asr::live_finish())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_ir_dictorfa_app_Native_liveCancel<'l>(_e: JNIEnv<'l>, _c: JClass<'l>) {
    asr::live_cancel();
}
