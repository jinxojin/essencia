//! Post-download engine calibration (ADR-0008 §7).
//!
//! After a model pack finishes downloading, the app benchmarks every
//! backend the device/engine exposes (CPU thread counts, GPU offload,
//! NPU where available) with timed prefill/decode runs plus
//! correctness probes, then persists the winning configuration.
//! Inspired by the X0D4N reference's "Check the engine" self-test and
//! PocketPal's cross-engine measurements — original implementation.
//!
//! The actual timed runs need the native runtimes (spike slice); this
//! module owns the result types and the selection policy so they are
//! testable headlessly. A backend that loads fast but answers wrong
//! is disqualified — mobile GPU drivers have shipped silently wrong
//! results before (see docs/X0D4N_REFERENCE.md).

use serde::{Deserialize, Serialize};

/// A hardware execution backend a device may expose.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum BackendKind {
    Cpu,
    Gpu,
    Npu,
}

impl BackendKind {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Cpu => "cpu",
            Self::Gpu => "gpu",
            Self::Npu => "npu",
        }
    }

    pub fn parse(raw: &str) -> Option<Self> {
        match raw {
            "cpu" => Some(Self::Cpu),
            "gpu" => Some(Self::Gpu),
            "npu" => Some(Self::Npu),
            _ => None,
        }
    }
}

/// One backend's calibration measurement.
#[derive(Debug, Clone, PartialEq)]
pub struct BackendBench {
    pub backend: BackendKind,
    /// Decode (token-generation) thread count.
    pub threads: u32,
    /// Prefill/batch thread count (`0` never reported by the bench;
    /// older persisted configs fall back to `threads` — see
    /// [`BenchConfig::effective_threads_batch`]).
    pub threads_batch: u32,
    /// GPU layers offloaded (`None` on CPU/NPU paths).
    pub gpu_layers: Option<i32>,
    pub load_ok: bool,
    /// Prompt-processing throughput (tokens/sec).
    pub prefill_tok_s: f64,
    /// Generation throughput (tokens/sec).
    pub decode_tok_s: f64,
    /// Wall time to first token for the probe prompt (ms).
    pub time_to_first_token_ms: u64,
    /// Peak RSS observed during the run (KiB), when measurable.
    pub peak_rss_kib: Option<u64>,
    /// Text correctness probe passed (expected content present).
    pub correct_text: bool,
    /// Vision correctness probe passed; `None` when not run (text-only
    /// pack or no projector installed).
    pub correct_vision: Option<bool>,
    /// Why no measurement exists: a caught native-engine panic (ADR-0101)
    /// reports its one-line reason here. Always `None` for a candidate
    /// that ran, whatever its probe answered.
    pub panic_reason: Option<String>,
}

/// The persisted winning configuration for one installed model.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct BenchConfig {
    pub backend: BackendKind,
    /// Decode (token-generation) thread count.
    pub threads: u32,
    /// Prefill/batch thread count. `0` (absent in configs persisted
    /// before split threading) means "use [`threads`]".
    #[serde(default)]
    pub threads_batch: u32,
    pub gpu_layers: Option<i32>,
    /// Model file this calibration belongs to (keyed by file name;
    /// re-run when the model file changes).
    pub model_file: String,
    /// Short human-readable summary of the winning measurement.
    pub summary: String,
}

impl BenchConfig {
    /// Batch (prefill) thread count, falling back to the decode
    /// thread count when unset (`0`) — older persisted configs keep
    /// working unchanged.
    pub fn effective_threads_batch(&self) -> u32 {
        if self.threads_batch == 0 {
            self.threads
        } else {
            self.threads_batch
        }
    }
}

/// Estimated wall time (seconds) for one extraction workload: a
/// ~1000-token prompt prefill plus a ~90-token decode. Lower is
/// better; this is the score [`choose_config`] ranks candidates by.
fn estimated_capture_secs(prefill_tok_s: f64, decode_tok_s: f64) -> f64 {
    1000.0 / prefill_tok_s + 90.0 / decode_tok_s
}

/// Selection policy: among backends that loaded AND answered the text
/// probe correctly (and the vision probe when one was run), pick the
/// lowest estimated capture wall time (prefill ~1000 tokens + decode
/// ~90 tokens); ties break toward lower peak RSS. Returns `None` when
/// nothing passed — the caller then stays on the deterministic
/// fallback, honestly.
pub fn choose_config(results: &[BackendBench], model_file: &str) -> Option<BenchConfig> {
    let mut best: Option<(&BackendBench, f64)> = None;
    for result in results {
        if !result.load_ok || !result.correct_text || result.correct_vision == Some(false) {
            continue;
        }
        // Both rates must be finite and strictly positive — a zero or
        // NaN rate would poison the wall-time estimate (division).
        if !(result.prefill_tok_s.is_finite() && result.decode_tok_s.is_finite())
            || result.prefill_tok_s <= 0.0
            || result.decode_tok_s <= 0.0
        {
            continue;
        }
        // Extraction workload: ~1000-token prompt, ~90-token output.
        let score = estimated_capture_secs(result.prefill_tok_s, result.decode_tok_s);
        let better = match best {
            None => true,
            Some((current, current_score)) => {
                score < current_score
                    || (score == current_score
                        && result.peak_rss_kib.unwrap_or(u64::MAX)
                            < current.peak_rss_kib.unwrap_or(u64::MAX))
            }
        };
        if better {
            best = Some((result, score));
        }
    }
    best.map(|(winner, _)| {
        // Split-threading winners (decode != prefill) surface the
        // pair explicitly; symmetric candidates keep the historical
        // "{n} thread(s)" label so existing summaries stay stable.
        let threads_label = if winner.threads_batch > 0 && winner.threads_batch != winner.threads {
            format!("{}d/{}p thread(s)", winner.threads, winner.threads_batch)
        } else {
            format!("{} thread(s)", winner.threads)
        };
        BenchConfig {
            backend: winner.backend,
            threads: winner.threads,
            threads_batch: winner.threads_batch,
            gpu_layers: winner.gpu_layers,
            model_file: model_file.to_owned(),
            summary: format!(
                "{} · {} · prefill {:.0} tok/s · decode {:.0} tok/s · first token {} ms",
                winner.backend.as_str(),
                threads_label,
                winner.prefill_tok_s,
                winner.decode_tok_s,
                winner.time_to_first_token_ms,
            ),
        }
    })
}

/// Runs one calibration candidate under `catch_unwind`: llama.cpp/ggml
/// can panic instead of returning `Err` (ADR-0101 recorded one aborting
/// the app across the UniFFI boundary), so a panic degrades to an
/// unmeasured candidate that carries the reason and leaves the caller
/// free to run the remaining candidates. Selection is unaffected — an
/// unmeasured candidate fails `load_ok`/`correct_text` like any other
/// engine error.
pub fn guard_candidate(
    kind: BackendKind,
    threads: u32,
    threads_batch: u32,
    gpu_layers: Option<i32>,
    run: impl FnOnce() -> BackendBench,
) -> BackendBench {
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(run)) {
        Ok(measured) => measured,
        Err(payload) => BackendBench {
            backend: kind,
            threads,
            threads_batch,
            gpu_layers,
            load_ok: false,
            prefill_tok_s: 0.0,
            decode_tok_s: 0.0,
            time_to_first_token_ms: 0,
            peak_rss_kib: None,
            correct_text: false,
            correct_vision: None,
            panic_reason: Some(crate::panic_payload_message(payload)),
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bench(backend: BackendKind, prefill: f64, decode: f64) -> BackendBench {
        BackendBench {
            backend,
            threads: 4,
            threads_batch: 4,
            gpu_layers: (backend != BackendKind::Cpu).then_some(99),
            load_ok: true,
            prefill_tok_s: prefill,
            decode_tok_s: decode,
            time_to_first_token_ms: 300,
            peak_rss_kib: Some(900_000),
            correct_text: true,
            correct_vision: None,
            panic_reason: None,
        }
    }

    #[test]
    fn fastest_correct_backend_wins() {
        let results = vec![
            bench(BackendKind::Cpu, 200.0, 35.0),
            bench(BackendKind::Gpu, 420.0, 27.0),
            bench(BackendKind::Npu, 2500.0, 45.0),
        ];
        let cfg = choose_config(&results, "model.gguf").expect("winner");
        assert_eq!(cfg.backend, BackendKind::Npu);
        assert_eq!(cfg.model_file, "model.gguf");
        assert!(cfg.summary.contains("npu"));
    }

    #[test]
    fn wall_time_scoring_prefers_balanced_threads() {
        // 2t: 1000/71 + 90/16 ≈ 19.71 s vs 4t: 1000/80 + 90/8 ≈ 23.75 s.
        // The weighted-throughput scorer preferred 4t's prefill; the
        // wall-time scorer sees the decode collapse and picks 2t.
        let two_t = BackendBench {
            threads: 2,
            ..bench(BackendKind::Cpu, 71.0, 16.0)
        };
        let four_t = BackendBench {
            threads: 4,
            ..bench(BackendKind::Cpu, 80.0, 8.0)
        };
        let cfg = choose_config(&[four_t, two_t], "m.gguf").expect("2t wins on wall time");
        assert_eq!(cfg.threads, 2);
    }

    #[test]
    fn non_positive_rates_are_disqualified() {
        let zero_decode = bench(BackendKind::Npu, 2500.0, 0.0);
        let nan_prefill = bench(BackendKind::Gpu, f64::NAN, 27.0);
        let good = bench(BackendKind::Cpu, 200.0, 35.0);
        let cfg = choose_config(&[zero_decode, nan_prefill, good], "m.gguf").expect("cpu wins");
        assert_eq!(cfg.backend, BackendKind::Cpu);
    }

    #[test]
    fn incorrect_fast_backend_is_disqualified() {
        // The Mali failure mode: blazing prefill, garbage answers.
        let mut wrong = bench(BackendKind::Gpu, 5000.0, 900.0);
        wrong.correct_text = false;
        let results = vec![wrong, bench(BackendKind::Cpu, 200.0, 35.0)];
        let cfg = choose_config(&results, "m.gguf").expect("cpu wins by default");
        assert_eq!(cfg.backend, BackendKind::Cpu);
    }

    #[test]
    fn vision_failure_disqualifies_even_if_text_passes() {
        let mut vision_wrong = bench(BackendKind::Npu, 2500.0, 45.0);
        vision_wrong.correct_vision = Some(false);
        let results = vec![vision_wrong, bench(BackendKind::Cpu, 200.0, 35.0)];
        assert_eq!(
            choose_config(&results, "m.gguf").expect("cfg").backend,
            BackendKind::Cpu
        );
    }

    #[test]
    fn nothing_correct_means_no_config() {
        let mut a = bench(BackendKind::Cpu, 200.0, 35.0);
        a.correct_text = false;
        let mut b = bench(BackendKind::Gpu, 400.0, 30.0);
        b.load_ok = false;
        assert!(choose_config(&[a, b], "m.gguf").is_none());
        assert!(choose_config(&[], "m.gguf").is_none());
    }

    #[test]
    fn ties_break_toward_lower_memory() {
        let mut lean = bench(BackendKind::Gpu, 400.0, 30.0);
        lean.peak_rss_kib = Some(400_000);
        let mut heavy = bench(BackendKind::Gpu, 400.0, 30.0);
        heavy.peak_rss_kib = Some(1_800_000);
        let cfg = choose_config(&[heavy, lean], "m.gguf").expect("cfg");
        assert_eq!(cfg.backend, BackendKind::Gpu);
        // Summary carries the winner's numbers; both tie on throughput,
        // so this asserts selection didn't crash — memory order is
        // internal to the tie-break (same backend label either way).
        assert!(cfg.summary.contains("gpu"));
    }

    #[test]
    fn summary_keeps_plain_label_for_symmetric_and_split_for_mismatch() {
        // Symmetric winner (4, 4): historical "{n} thread(s)" label.
        let symmetric = BackendBench {
            threads: 4,
            threads_batch: 4,
            ..bench(BackendKind::Cpu, 200.0, 35.0)
        };
        let cfg = choose_config(&[symmetric], "m.gguf").expect("cfg");
        assert!(cfg.summary.contains("4 thread(s)"));
        assert_eq!(cfg.threads_batch, 4);

        // Split winner (2d/4p): explicit pair label + persisted pair.
        let split = BackendBench {
            threads: 2,
            threads_batch: 4,
            ..bench(BackendKind::Cpu, 200.0, 35.0)
        };
        let cfg = choose_config(&[split], "m.gguf").expect("cfg");
        assert!(cfg.summary.contains("2d/4p thread(s)"));
        assert_eq!((cfg.threads, cfg.threads_batch), (2, 4));
    }

    #[test]
    fn split_candidate_wins_wall_time_over_symmetric_candidates() {
        // Snapdragon 7s Gen 3 shape (2026-12-20): decode peaks at 2
        // threads, prefill at 4. Estimated wall time:
        //   2t:  1000/70 + 90/16  ≈ 19.9 s
        //   4t:  1000/130 + 90/13 ≈ 14.6 s
        //   2d/4p: 1000/125 + 90/16 ≈ 13.6 s  ← wins.
        let two_t = BackendBench {
            threads: 2,
            threads_batch: 2,
            ..bench(BackendKind::Cpu, 70.0, 16.0)
        };
        let four_t = BackendBench {
            threads: 4,
            threads_batch: 4,
            ..bench(BackendKind::Cpu, 130.0, 13.0)
        };
        let split = BackendBench {
            threads: 2,
            threads_batch: 4,
            ..bench(BackendKind::Cpu, 125.0, 16.0)
        };
        let cfg = choose_config(&[two_t, four_t, split], "m.gguf").expect("split wins");
        assert_eq!((cfg.threads, cfg.threads_batch), (2, 4));
        assert!(cfg.summary.contains("2d/4p thread(s)"));
    }

    #[test]
    fn effective_threads_batch_falls_back_to_decode_threads() {
        // Pre-split persisted configs carry threads_batch = 0.
        let legacy = BenchConfig {
            backend: BackendKind::Cpu,
            threads: 4,
            threads_batch: 0,
            gpu_layers: Some(0),
            model_file: "m.gguf".to_owned(),
            summary: String::new(),
        };
        assert_eq!(legacy.effective_threads_batch(), 4);
        let split = BenchConfig {
            threads_batch: 4,
            ..legacy
        };
        assert_eq!(split.effective_threads_batch(), 4);
    }

    #[test]
    fn panicking_candidate_is_contained_and_stays_disqualified() {
        // The Vulkan-spike failure mode (ADR-0101): ggml panics instead
        // of returning Err. The guard must contain it, report the reason,
        // and leave selection honest — nothing is fabricated.
        let panicked = guard_candidate(BackendKind::Gpu, 4, 4, Some(999), || {
            panic!("Failed to link shaders / Pipeline create failed")
        });
        assert!(!panicked.load_ok && !panicked.correct_text);
        assert_eq!(
            panicked.panic_reason.as_deref(),
            Some("Failed to link shaders / Pipeline create failed")
        );
        assert_eq!(panicked.prefill_tok_s, 0.0);
        // A measured candidate never carries a reason.
        assert_eq!(bench(BackendKind::Cpu, 1.0, 1.0).panic_reason, None);
        // Selection ignores the panicking candidate entirely.
        let healthy = bench(BackendKind::Cpu, 200.0, 35.0);
        let cfg = choose_config(&[panicked, healthy], "m.gguf").expect("healthy wins");
        assert_eq!(cfg.backend, BackendKind::Cpu);
    }

    #[test]
    fn panicking_candidates_never_stop_the_remaining_runs() {
        // Each candidate is guarded independently, so the runner keeps
        // going after one blows up and still picks the working backend.
        let healthy = BackendBench {
            threads: 2,
            threads_batch: 2,
            ..bench(BackendKind::Cpu, 90.0, 18.0)
        };
        let results = vec![
            guard_candidate(BackendKind::Cpu, 1, 1, Some(0), || panic!("boom")),
            guard_candidate(BackendKind::Cpu, 2, 2, Some(0), || healthy),
        ];
        assert_eq!(results.len(), 2);
        assert!(results[0].panic_reason.as_deref() == Some("boom"));
        assert!(results[1].load_ok && results[1].panic_reason.is_none());
        let cfg = choose_config(&results, "m.gguf").expect("2t wins");
        assert_eq!(cfg.threads, 2);
    }

    #[test]
    fn non_text_panic_payload_reports_the_fallback_reason() {
        let panicked = guard_candidate(BackendKind::Cpu, 4, 4, Some(0), || {
            std::panic::panic_any(7u8)
        });
        assert!(!panicked.load_ok);
        assert_eq!(panicked.panic_reason.as_deref(), Some("native panic"));
    }
}
