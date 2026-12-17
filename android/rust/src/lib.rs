//! Dictor-FA for Android: the same tinyasr engine as the desktop app, behind a small JNI bridge.
pub mod asr;
pub mod resample;

#[cfg(feature = "jni-bridge")]
mod bridge;
