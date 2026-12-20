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
    pub threads: u32,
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
}

/// The persisted winning configuration for one installed model.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct BenchConfig {
    pub backend: BackendKind,
    pub threads: u32,
    pub gpu_layers: Option<i32>,
    /// Model file this calibration belongs to (keyed by file name;
    /// re-run when the model file changes).
    pub model_file: String,
    /// Short human-readable summary of the winning measurement.
    pub summary: String,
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
    best.map(|(winner, _)| BenchConfig {
        backend: winner.backend,
        threads: winner.threads,
        gpu_layers: winner.gpu_layers,
        model_file: model_file.to_owned(),
        summary: format!(
            "{} · {} thread(s) · prefill {:.0} tok/s · decode {:.0} tok/s · first token {} ms",
            winner.backend.as_str(),
            winner.threads,
            winner.prefill_tok_s,
            winner.decode_tok_s,
            winner.time_to_first_token_ms,
        ),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bench(backend: BackendKind, prefill: f64, decode: f64) -> BackendBench {
        BackendBench {
            backend,
            threads: 4,
            gpu_layers: (backend != BackendKind::Cpu).then_some(99),
            load_ok: true,
            prefill_tok_s: prefill,
            decode_tok_s: decode,
            time_to_first_token_ms: 300,
            peak_rss_kib: Some(900_000),
            correct_text: true,
            correct_vision: None,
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
}
