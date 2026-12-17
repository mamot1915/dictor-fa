# Dictor-FA for Android

Same engine as the Windows app (tinyasr `en-fa` Zipformer2 + Silero VAD), fully offline.

- **Dictation**: hold the button and speak, or tap once for hands-free (tap again to stop).
- **Audio files**: pick a file or use *Share / Open with* from any app. mp3, m4a/aac, wav, flac, ogg/opus, mkv, caf, aiff. Optional SRT subtitles.
- Language: Auto (FA+EN) / Persian / English.
- Copy, share, or save the result as .txt / .srt.

## Build the APK

**GitHub Actions (easiest):** put this `android/` folder and `.github/workflows/android.yml` in your repo, open
*Actions → Android APK → Run workflow*, then download `dictor-fa-android` from the run's artifacts.

**Locally:** Android SDK + NDK, Rust with `rustup target add aarch64-linux-android`, `cargo install cargo-ndk`:

```
cd android/rust && cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release
cd .. && gradle assembleRelease
```

The APK is signed with the debug key so it installs directly; use your own key if you publish it.
The two model files are read from `../assets/models` (already in the repo), so they are not duplicated.
