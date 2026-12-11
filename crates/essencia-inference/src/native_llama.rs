//! llama.cpp text engine (ADR-0008 slice 1 spike; feature
//! `native-llama`).
//!
//! Original Rust over the `llama-cpp-2` bindings: load a GGUF, tokenize
//! a fully rendered prompt, prefill, then greedily/temperature-sample
//! up to a token cap. The model is loaded per call for now (mmap makes
//! this cheap); a cached engine is slice-3 work. Vision/mtmd is
//! slice 5 — this module is text-only and callers must not pass image
//! content here.

use std::num::NonZeroU32;
use std::path::Path;
use std::sync::OnceLock;
use std::time::Instant;

use llama_cpp_2::context::params::LlamaContextParams;
use llama_cpp_2::llama_backend::LlamaBackend;
use llama_cpp_2::llama_batch::LlamaBatch;
use llama_cpp_2::model::params::LlamaModelParams;
use llama_cpp_2::sampling::LlamaSampler;

use crate::bench::{BackendBench, BackendKind};
use crate::extraction::InferenceError;

/// Runtime knobs for one generation. `gpu_layers = 0` is the CPU
/// baseline this spike ships; the calibration bench (ADR-0008 §6)
/// measures thread counts (and GPU layers when a Vulkan build exists).
#[derive(Debug, Clone)]
pub struct LlamaConfig {
    pub n_ctx: u32,
    pub threads: u32,
    pub gpu_layers: i32,
    pub max_tokens: u32,
}

impl Default for LlamaConfig {
    fn default() -> Self {
        Self {
            n_ctx: 4096,
            threads: 4,
            gpu_layers: 0,
            max_tokens: 1024,
        }
    }
}

/// Measured generation: text plus the timings calibration needs.
#[derive(Debug, Clone)]
pub struct GenerationStats {
    pub text: String,
    pub prompt_tokens: usize,
    pub generated_tokens: usize,
    pub load_ms: u64,
    pub prefill_ms: u64,
    pub decode_ms: u64,
    pub time_to_first_token_ms: u64,
}

fn backend() -> Result<&'static LlamaBackend, InferenceError> {
    static BACKEND: OnceLock<llama_cpp_2::Result<LlamaBackend>> = OnceLock::new();
    BACKEND
        .get_or_init(LlamaBackend::init)
        .as_ref()
        .map_err(|err| InferenceError::Unavailable(format!("llama.cpp backend init failed: {err}")))
}

/// Whether this build was compiled with a GPU backend llama.cpp can
/// offload to (Vulkan/OpenCL features — off in the CPU spike build).
pub fn supports_gpu_offload() -> bool {
    backend().is_ok_and(|backend| backend.supports_gpu_offload())
}

fn unavailable(message: String) -> InferenceError {
    InferenceError::Unavailable(message)
}

/// Generates completion text for a fully rendered `prompt`.
pub fn generate_text(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
) -> Result<String, InferenceError> {
    Ok(generate_measured(model_path, prompt, config, temperature)?.text)
}

/// Like [`generate_text`] but also returns load/prefill/decode timings
/// for the calibration bench.
pub fn generate_measured(
    model_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
) -> Result<GenerationStats, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "text model file not found: {model_path}"
        )));
    }
    let backend = backend()?;

    let load_started = Instant::now();
    let mut model_params = LlamaModelParams::default();
    if config.gpu_layers > 0 {
        model_params =
            model_params.with_n_gpu_layers(u32::try_from(config.gpu_layers).unwrap_or(u32::MAX));
    }
    let model = load_model(backend, model_path, &model_params)?;
    let vocab = model.vocab();

    let threads = i32::try_from(config.threads.clamp(1, 16)).unwrap_or(4);
    let ctx_params = LlamaContextParams::default()
        .with_n_ctx(NonZeroU32::new(config.n_ctx.max(64)))
        .with_n_threads(threads)
        .with_n_threads_batch(threads);
    let mut ctx = model
        .new_context(backend, ctx_params)
        .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;
    let load_ms = load_started.elapsed().as_millis() as u64;

    // ChatML special tokens (<|im_start|> etc.) must tokenize as
    // specials; plain text is unaffected by parse_special.
    let prompt_tokens = vocab.tokenize(prompt.as_bytes(), false, true);
    if prompt_tokens.is_empty() {
        return Err(InferenceError::Rejected(
            "empty prompt tokenized to nothing".to_owned(),
        ));
    }
    let budget = (config.n_ctx as usize).saturating_sub(prompt_tokens.len());
    if budget == 0 {
        return Err(InferenceError::Rejected(format!(
            "prompt ({} tokens) does not fit the {}-token context",
            prompt_tokens.len(),
            config.n_ctx
        )));
    }
    let max_new = (config.max_tokens as usize).min(budget);

    let prefill_started = Instant::now();
    let mut batch = LlamaBatch::new(prompt_tokens.len(), 1);
    batch
        .add_sequence(&prompt_tokens, 0, false)
        .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
    ctx.decode(&mut batch)
        .map_err(|err| unavailable(format!("llama.cpp prefill failed: {err}")))?;
    let prefill_ms = prefill_started.elapsed().as_millis() as u64;

    let mut sampler = if temperature <= 0.01 {
        LlamaSampler::greedy()
    } else {
        LlamaSampler::chain(
            [LlamaSampler::temp(temperature), LlamaSampler::dist(42)],
            false,
        )
    };

    let decode_started = Instant::now();
    let mut output: Vec<llama_cpp_2::token::LlamaToken> = Vec::new();
    let mut first_token_ms = prefill_ms;
    for _ in 0..max_new {
        let token = sampler.sample(&ctx, -1);
        sampler.accept(token);
        if vocab.is_eog(token) {
            break;
        }
        if output.is_empty() {
            first_token_ms = prefill_ms + decode_started.elapsed().as_millis() as u64;
        }
        output.push(token);
        // Generation-step tokens continue at position prompt_len + i
        // (`add_sequence` always starts at 0, which llama.cpp rejects
        // once the KV cache is non-empty — spike finding).
        let pos = i32::try_from(prompt_tokens.len() + output.len() - 1).unwrap_or(i32::MAX);
        let mut next = LlamaBatch::new(1, 1);
        next.add(token, pos, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        ctx.decode(&mut next)
            .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;
    }
    let decode_ms = decode_started.elapsed().as_millis() as u64;

    let bytes = vocab.detokenize(&output, true, false);
    let text = String::from_utf8_lossy(&bytes).into_owned();
    Ok(GenerationStats {
        text,
        prompt_tokens: prompt_tokens.len(),
        generated_tokens: output.len(),
        load_ms,
        prefill_ms,
        decode_ms,
        time_to_first_token_ms: first_token_ms,
    })
}

fn load_model(
    backend: &LlamaBackend,
    model_path: &str,
    params: &LlamaModelParams,
) -> Result<llama_cpp_2::model::LlamaModel, InferenceError> {
    llama_cpp_2::model::LlamaModel::load_from_file(backend, model_path, params)
        .map_err(|err| unavailable(format!("failed to load text model: {err}")))
}

const BENCH_PROMPT: &str = "What is 2 + 2? Answer with just the number, nothing else.";
const BENCH_EXPECTED: &str = "4";

/// Calibration runner (ADR-0008 §6): measures each candidate config
/// (CPU thread counts, plus a GPU-offload entry when this build has a
/// GPU backend) and returns one [`BackendBench`] per candidate. A
/// candidate that fails to load, generate, or answer the correctness
/// probe is reported with `load_ok`/`correct_text` false — speed can
/// never rescue wrong answers (the selection policy enforces that).
pub fn benchmark_text_model(model_path: &str, thread_counts: &[u32]) -> Vec<BackendBench> {
    let mut candidates: Vec<(BackendKind, u32, i32)> = thread_counts
        .iter()
        .map(|&threads| (BackendKind::Cpu, threads, 0))
        .collect();
    if supports_gpu_offload() {
        let threads = thread_counts.first().copied().unwrap_or(4);
        candidates.push((BackendKind::Gpu, threads, 999));
    }
    candidates
        .into_iter()
        .map(|(kind, threads, gpu_layers)| {
            let config = LlamaConfig {
                threads,
                gpu_layers,
                max_tokens: 32,
                ..LlamaConfig::default()
            };
            let probe = crate::prompt::build_chat_prompt(
                "You are a helpful assistant. Answer concisely.",
                BENCH_PROMPT,
                false,
            );
            match generate_measured(model_path, &probe, &config, 0.0) {
                Ok(stats) => BackendBench {
                    backend: kind,
                    threads,
                    gpu_layers: (kind == BackendKind::Cpu).then_some(0).or(Some(gpu_layers)),
                    load_ok: true,
                    prefill_tok_s: per_second(stats.prompt_tokens, stats.prefill_ms),
                    decode_tok_s: per_second(stats.generated_tokens, stats.decode_ms),
                    time_to_first_token_ms: stats.time_to_first_token_ms,
                    peak_rss_kib: peak_rss_kib(),
                    correct_text: stats.text.contains(BENCH_EXPECTED),
                    // Vision probe lands with the mtmd slice (slice 5).
                    correct_vision: None,
                },
                Err(_) => BackendBench {
                    backend: kind,
                    threads,
                    gpu_layers: Some(gpu_layers),
                    load_ok: false,
                    prefill_tok_s: 0.0,
                    decode_tok_s: 0.0,
                    time_to_first_token_ms: 0,
                    peak_rss_kib: None,
                    correct_text: false,
                    correct_vision: None,
                },
            }
        })
        .collect()
}

fn per_second(tokens: usize, ms: u64) -> f64 {
    if tokens == 0 || ms == 0 {
        return 0.0;
    }
    tokens as f64 / (ms as f64 / 1000.0)
}

/// Peak RSS (KiB) from /proc/self/status where available (Linux /
/// Android); `None` elsewhere. The bench tie-break treats unknown as
/// worst-case.
fn peak_rss_kib() -> Option<u64> {
    let status = std::fs::read_to_string("/proc/self/status").ok()?;
    for line in status.lines() {
        if let Some(rest) = line.strip_prefix("VmHWM:") {
            return rest.trim().strip_suffix("kB")?.trim().parse().ok();
        }
    }
    None
}

#[cfg(test)]
mod spike_tests {
    use super::*;

    /// Slice-1 host proof: loads a tiny GGUF and generates text.
    /// Run with: ESSENCIA_SPIKE_GGUF=/path/to/stories15M-q4_0.gguf \
    ///   cargo test -p essencia-inference --features native-llama \
    ///   spike_tiny_gguf -- --ignored --nocapture
    #[test]
    #[ignore = "requires a tiny GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_tiny_gguf_generates() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a tiny GGUF path");
        let config = LlamaConfig {
            max_tokens: 24,
            ..LlamaConfig::default()
        };
        let stats = generate_measured(&model, "Hello, my name is", &config, 0.0)
            .expect("tiny GGUF generation");
        eprintln!(
            "generated {} tokens (prefill {} ms, decode {} ms): {:?}",
            stats.generated_tokens, stats.prefill_ms, stats.decode_ms, stats.text
        );
        assert!(!stats.text.trim().is_empty(), "model produced no text");
    }

    /// Slice-1 calibration proof on the host: benchmarks CPU thread
    /// counts and shows the selection policy picking a winner.
    #[test]
    #[ignore = "requires a tiny GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_benchmark_and_choose() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a tiny GGUF path");
        let results = benchmark_text_model(&model, &[1, 2, 4]);
        for result in &results {
            eprintln!(
                "{} threads={} load_ok={} correct={} prefill={:.0} tok/s decode={:.0} tok/s ttft={} ms rss={:?} KiB",
                result.backend.as_str(),
                result.threads,
                result.load_ok,
                result.correct_text,
                result.prefill_tok_s,
                result.decode_tok_s,
                result.time_to_first_token_ms,
                result.peak_rss_kib
            );
        }
        let winner = crate::bench::choose_config(&results, "tiny.gguf");
        eprintln!("chosen: {winner:?}");
        // The tiny story model is a base model: it loads and runs (the
        // measurements above are the spike proof) but cannot pass the
        // instruction correctness probe, so no winner is expected
        // here — `choose_config` declines honestly. Winner selection
        // itself is covered by the synthetic policy tests in bench.rs
        // and will be exercised end-to-end with an instruct model.
        assert!(results.iter().any(|r| r.load_ok));
        assert!(
            results
                .iter()
                .any(|r| r.prefill_tok_s > 0.0 && r.decode_tok_s > 0.0)
        );
    }
}
