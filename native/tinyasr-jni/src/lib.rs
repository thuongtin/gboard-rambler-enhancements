//! TinyASR speech engine bridge for Gboard Rambler Enhancements.
//!
//! Wraps Telegram's TinyASR (`dkaraush/tinyasr`) behind a small, panic-safe surface
//! invoked over JNI from `dev.abotmaker.ramblerenhancements.RamblerTinyAsrNative`.

use std::sync::Arc;

use tinyasr::{Event, Models, Options, SAMPLE_RATE, Session, Transcription, Word};

#[cfg(target_os = "android")]
mod android;

/// Context biasing boost applied to user vocabulary phrases (matches Keyless tuning).
const WORD_SCORE: f32 = 1.5;
/// TinyASR drops context phrases beyond this limit.
const MAX_WORDS: usize = 64;

pub struct Engine {
    models: Arc<Models>,
}

impl Engine {
    pub fn load(asr: &str, vad: &str, para: Option<&str>, threads: usize) -> Result<Engine, String> {
        let mut models = Models::load_file(asr, vad)
            .map_err(|e| format!("cannot load the speech model: {e}"))?;
        if let Some(p) = para
            && !p.is_empty()
        {
            let _ = models.set_para_file(Some(p.as_ref()));
        }
        models.set_threads(threads.max(1));
        Ok(Engine {
            models: Arc::new(models),
        })
    }

    pub fn langs(&self) -> Vec<String> {
        self.models.langs().into_iter().map(String::from).collect()
    }

    pub fn dictate(
        &self,
        lang: &str,
        words: &[String],
        beam: usize,
        live: bool,
    ) -> Result<Dictation, String> {
        let models = Arc::clone(&self.models);
        // SAFETY: `models` lives on the heap behind an `Arc` that is stored in `Dictation`
        // and dropped strictly after `full` and `live` (Rust drops struct fields in declaration order).
        let m: &'static Models = unsafe { &*Arc::as_ptr(&models) };
        let phrases: Vec<&str> = words
            .iter()
            .map(|w| w.trim())
            .filter(|w| !w.is_empty())
            .take(MAX_WORDS)
            .collect();
        let mut full = Transcription::new(m, lang, beam.max(1))?;
        if !phrases.is_empty() {
            full.set_context_phrases(&phrases, WORD_SCORE);
        }
        let live_session = if live {
            let start = std::time::Instant::now();
            let clock: Box<dyn Fn() -> f64> = Box::new(move || start.elapsed().as_secs_f64());
            let mut s = Session::new(
                m,
                lang,
                Options {
                    clock: Some(clock),
                    beam: 1,
                    low_cpu: true,
                    ..Default::default()
                },
            )?;
            if !phrases.is_empty() {
                s.set_context_phrases(&phrases, WORD_SCORE);
            }
            Some(s)
        } else {
            None
        };
        Ok(Dictation {
            full,
            live: live_session,
            text: String::new(),
            shown: String::new(),
            open: String::new(),
            samples: 0,
            _models: models,
        })
    }
}

/// One active dictation session.
///
/// Field declaration order is significant: `full` and `live` borrow from `_models` and
/// must be dropped before `_models`.
pub struct Dictation {
    full: Transcription<'static>,
    live: Option<Session<'static>>,
    text: String,
    shown: String,
    open: String,
    samples: usize,
    _models: Arc<Models>,
}

impl Dictation {
    /// Appends 16 kHz mono float32 PCM samples in `[-1.0, 1.0]`.
    pub fn push(&mut self, pcm: &[f32]) {
        if pcm.is_empty() {
            return;
        }
        self.samples += pcm.len();
        self.full.push(pcm);
        while let Some(ws) = self.full.next() {
            append_words(&ws, &mut self.text);
        }
        if let Some(session) = &mut self.live {
            for event in session.push(pcm) {
                match event {
                    Event::Commit(ws) => {
                        append_words(&ws, &mut self.shown);
                        self.open.clear();
                    }
                    Event::Replace(ws) => {
                        self.shown.clear();
                        append_words(&ws, &mut self.shown);
                    }
                    Event::Partial { open, tail } => {
                        self.open.clear();
                        append_words(&open, &mut self.open);
                        append_words(&tail, &mut self.open);
                    }
                    Event::Eou { .. } => {}
                }
            }
        }
    }

    /// Returns the best live preview string decoded so far.
    pub fn preview(&self) -> String {
        if self.live.is_none() {
            return self.text.clone();
        }
        match (self.shown.is_empty(), self.open.is_empty()) {
            (_, true) => self.shown.clone(),
            (true, _) => self.open.clone(),
            _ => format!("{} {}", self.shown, self.open),
        }
    }

    /// Finalizes decoding and returns the full transcript.
    pub fn finish(mut self) -> String {
        self.live = None;
        self.full.finish();
        while let Some(ws) = self.full.next() {
            append_words(&ws, &mut self.text);
        }
        std::mem::take(&mut self.text).trim().to_string()
    }

    pub fn seconds(&self) -> f32 {
        self.samples as f32 / SAMPLE_RATE as f32
    }
}

/// Appends decoded words with language-appropriate spacing.
fn append_words(ws: &[Word], out: &mut String) {
    for w in ws {
        let broken = w.text.starts_with('\n') || out.ends_with('\n');
        if !out.is_empty() && !w.join && !broken {
            out.push(' ');
        }
        out.push_str(&w.text);
    }
}

/// Spoken language detector backed by TinyLID.
pub struct Detector(tinyasr::lid::Model);

impl Detector {
    pub fn load(model: &str, vad: &str, threads: usize) -> Result<Detector, String> {
        let mut m = tinyasr::lid::Model::from_file(model)
            .map_err(|e| format!("cannot load the language detector: {e}"))?;
        let vad_bytes = std::fs::read(vad).map_err(|e| e.to_string())?;
        m.set_vad(&vad_bytes)?;
        m.set_threads(threads.max(1));
        Ok(Detector(m))
    }

    pub fn detect(&self, pcm: &[f32], candidates: &[&str]) -> Option<(String, f32)> {
        self.0.detect(pcm, candidates)
    }
}

pub fn engine_version() -> u32 {
    tinyasr::version()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn word(text: &str, join: bool) -> Word {
        Word {
            text: text.into(),
            start: 0.0,
            end: 0.0,
            join,
        }
    }

    #[test]
    fn joins_spaced_and_unspaced_words_and_breaks() {
        let mut out = String::new();
        append_words(
            &[
                word("Xin", false),
                word("chào,", false),
                word("thế", false),
                word("giới.", false),
                word("\n\n", true),
                word("Tiếp", false),
                word("theo", false),
            ],
            &mut out,
        );
        assert_eq!(out, "Xin chào, thế giới.\n\nTiếp theo");

        out.clear();
        append_words(&[word("你", false), word("好", true)], &mut out);
        assert_eq!(out, "你好");
    }

    #[test]
    fn reports_tinyasr_version() {
        assert_eq!(engine_version(), 10);
    }

    #[test]
    fn catch_unwind_intercepts_panics_in_release_profile() {
        assert!(
            cfg!(panic = "unwind"),
            "JNI bridge release profile must use panic = \"unwind\" so catch_unwind works"
        );
        let caught = std::panic::catch_unwind(|| -> Result<(), String> {
            panic!("simulated native engine panic");
        });
        assert!(caught.is_err(), "catch_unwind must intercept panics instead of aborting");
    }
}
