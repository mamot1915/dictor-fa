use std::fs::File;
use std::io::Read;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use flate2::read::GzDecoder;
use symphonia::core::codecs::audio::AudioDecoderOptions;
use symphonia::core::codecs::registry::CodecRegistry;
use symphonia::core::common::Tier;
use symphonia::core::formats::{FormatOptions, TrackType, probe::Hint};
use symphonia::core::io::MediaSourceStream;
use symphonia_opus::OpusDecoder;
use tinyasr::{Event, Files, Models, Options, Session, Word};

use crate::resample::Resampler16k;

static MODELS: OnceLock<Models> = OnceLock::new();
/// Set to true to stop the file transcription that is running.
pub static CANCEL: AtomicBool = AtomicBool::new(false);

fn gunzip(path: &str) -> Result<Vec<u8>, String> {
    let file = File::open(path).map_err(|e| format!("cannot open {path}: {e}"))?;
    let mut out = Vec::new();
    GzDecoder::new(file)
        .read_to_end(&mut out)
        .map_err(|e| format!("cannot unpack {path}: {e}"))?;
    Ok(out)
}

/// Loads the en-fa model and Silero VAD (both `.gz`) once. Safe to call again.
pub fn init(asr_gz: &str, vad_gz: &str, threads: usize) -> Result<(), String> {
    if MODELS.get().is_some() {
        return Ok(());
    }
    let asr = gunzip(asr_gz)?;
    let vad = gunzip(vad_gz)?;
    let mut models = Models::load(Files { asr: &asr, vad: &vad })
        .map_err(|e| format!("tinyasr init failed: {e}"))?;
    models.set_threads(threads.clamp(1, 4));
    let _ = MODELS.set(models);
    Ok(())
}

fn models() -> Result<&'static Models, String> {
    MODELS.get().ok_or_else(|| "model is not loaded".to_string())
}

/// "fa", "en" or anything else = auto (fa + en), the same as the desktop app.
fn langs_for(code: &str) -> (&'static [&'static str], &'static str) {
    match code.to_ascii_lowercase().as_str() {
        "en" => (&["en"], "en"),
        "fa" => (&["fa"], "fa"),
        _ => (&["fa", "en"], "fa"),
    }
}

fn new_session(lang: &str, low_cpu: bool) -> Result<Session<'static>, String> {
    let m = models()?;
    let (langs, start) = langs_for(lang);
    let started = Instant::now();
    Ok(Session::new(
        m,
        langs,
        Options {
            start_lang: start.to_string(),
            clock: Some(Box::new(move || started.elapsed().as_secs_f64())),
            decode_rtf: 0.1,
            beam: tinyasr::DEFAULT_BEAM,
            low_cpu,
        },
    ))
}

/// Same joining rule as the desktop app: a space before every word unless `join` is set.
pub fn append_words(out: &mut String, has_any: &mut bool, words: &[Word]) {
    for w in words {
        if *has_any && !w.join {
            out.push(' ');
        }
        out.push_str(&w.text);
        *has_any = true;
    }
}

pub fn format_srt(words: &[Word]) -> String {
    fn stamp(t: f32) -> String {
        let ms = (t.max(0.0) * 1000.0).round() as u64;
        format!("{:02}:{:02}:{:02},{:03}", ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000)
    }
    let mut out = String::new();
    for (i, w) in words.iter().enumerate() {
        let end = w.end.max(w.start + 0.04);
        out.push_str(&format!("{}\n{} --> {}\n{}\n\n", i + 1, stamp(w.start), stamp(end), w.text));
    }
    out
}

pub struct FileResult {
    pub text: String,
    pub words: Vec<Word>,
}

/// Transcribes an audio file (mp3, m4a/aac, wav, flac, ogg/opus, mkv, caf, aiff...).
/// Returns Ok(None) if cancelled. `progress` gets 0..=99.
pub fn transcribe_file(
    path: &Path,
    lang: &str,
    low_cpu: bool,
    progress: &mut dyn FnMut(u32),
) -> Result<Option<FileResult>, String> {
    CANCEL.store(false, Ordering::Release);
    let file = File::open(path).map_err(|e| format!("Could not open file: {e}"))?;
    let stream = MediaSourceStream::new(Box::new(file), Default::default());
    let mut hint = Hint::new();
    if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
        hint.with_extension(ext);
    }
    let mut format = symphonia::default::get_probe()
        .probe(&hint, stream, FormatOptions::default(), Default::default())
        .map_err(|e| format!("Audio file unsupported or damaged: {e}"))?;
    let track = format
        .default_track(TrackType::Audio)
        .ok_or("No audio track in this file.")?;
    let params = track
        .codec_params
        .as_ref()
        .and_then(|p| p.audio())
        .ok_or("Audio codec could not be determined.")?;
    let track_id = track.id;
    let start = track.start_ts.get();
    let duration = track.duration.map(|d| d.get()).filter(|&v| v > 0);
    let mut codecs = CodecRegistry::new();
    symphonia::default::register_enabled_codecs(&mut codecs);
    codecs.register_audio_decoder_at_tier::<OpusDecoder>(Tier::Fallback);
    let mut decoder = codecs
        .make_audio_decoder(params, &AudioDecoderOptions::default())
        .map_err(|e| format!("Unsupported audio codec: {e}"))?;

    let mut session = new_session(lang, low_cpu)?;
    let mut text = String::new();
    let mut has_words = false;
    let mut all: Vec<Word> = Vec::new();
    let mut accept = |events: Vec<Event>| {
        for ev in events {
            if let Event::Commit(words) = ev {
                append_words(&mut text, &mut has_words, &words);
                all.extend(words);
            }
        }
    };

    let mut next_notice = Instant::now();
    let mut samples = Vec::<f32>::new();
    let mut filter: Option<(u32, Resampler16k)> = None;
    while !CANCEL.load(Ordering::Acquire) {
        let Some(packet) = format
            .next_packet()
            .map_err(|e| format!("Could not read audio track: {e}"))?
        else {
            if let Some((_, r)) = &mut filter {
                progress(99);
                accept(session.push(&r.finish()));
            }
            accept(session.finish());
            drop(accept);
            return Ok(Some(FileResult { text, words: all }));
        };
        if packet.track_id != track_id {
            continue;
        }
        let audio = decoder
            .decode(&packet)
            .map_err(|e| format!("Could not decode audio: {e}"))?;
        let rate = audio.spec().rate();
        let channels = audio.spec().channels().count();
        if !(1..=32).contains(&channels) || !(8_000..=384_000).contains(&rate) {
            return Err("Only 1-32 channels at 8-384 kHz are supported.".into());
        }
        if filter.as_ref().is_some_and(|(prev, _)| *prev != rate)
            && let Some((_, mut prev)) = filter.take()
        {
            accept(session.push(&prev.finish()));
        }
        let (_, resampler) = filter.get_or_insert_with(|| (rate, Resampler16k::new(rate)));
        samples.clear();
        audio.copy_to_vec_interleaved(&mut samples);
        for s in &mut samples {
            if !s.is_finite() {
                *s = 0.0;
            }
        }
        for chunk in samples.chunks((rate as usize / 25) * channels) {
            if CANCEL.load(Ordering::Acquire) {
                return Ok(None);
            }
            let (pcm, _) = resampler.push(chunk, channels);
            accept(session.push(&pcm));
        }
        if next_notice <= Instant::now()
            && let Some(duration) = duration
        {
            let done = packet.pts.get().saturating_sub(start).max(0) as u64;
            let pos = done.saturating_add(packet.dur.get()).min(duration);
            progress((pos.saturating_mul(99) / duration) as u32);
            next_notice = Instant::now() + Duration::from_millis(180);
        }
    }
    Ok(None)
}

// ---------------------------------------------------------------- live dictation

struct Live {
    session: Session<'static>,
    committed: String,
    has_any: bool,
    partial: String,
}
// The session only holds a monotonic-clock closure; every access goes through the mutex below.
unsafe impl Send for Live {}

static LIVE: Mutex<Option<Live>> = Mutex::new(None);

pub fn live_start(lang: &str, low_cpu: bool) -> Result<(), String> {
    let session = new_session(lang, low_cpu)?;
    *LIVE.lock().unwrap() = Some(Live { session, committed: String::new(), has_any: false, partial: String::new() });
    Ok(())
}

fn live_apply(live: &mut Live, events: Vec<Event>) {
    for ev in events {
        match ev {
            Event::Commit(words) => {
                append_words(&mut live.committed, &mut live.has_any, &words);
                live.partial.clear();
            }
            Event::Partial { open, tail } => {
                let mut s = String::new();
                let mut has = live.has_any;
                append_words(&mut s, &mut has, &open);
                append_words(&mut s, &mut has, &tail);
                live.partial = s;
            }
            _ => {}
        }
    }
}

fn live_text(live: &Live) -> String {
    if live.partial.is_empty() {
        live.committed.clone()
    } else if live.has_any {
        format!("{} {}", live.committed, live.partial)
    } else {
        live.partial.clone()
    }
}

/// Feeds 16 kHz mono f32 samples; returns the text so far (committed + not yet final).
pub fn live_push(pcm16k: &[f32]) -> Result<String, String> {
    let mut g = LIVE.lock().unwrap();
    let live = g.as_mut().ok_or("no live session")?;
    let ev = live.session.push(pcm16k);
    live_apply(live, ev);
    Ok(live_text(live))
}

/// Ends the session and returns the final text.
pub fn live_finish() -> Result<String, String> {
    let mut g = LIVE.lock().unwrap();
    let mut live = g.take().ok_or("no live session")?;
    let ev = live.session.finish();
    live_apply(&mut live, ev);
    live.partial.clear();
    Ok(live.committed)
}

pub fn live_cancel() {
    *LIVE.lock().unwrap() = None;
}
