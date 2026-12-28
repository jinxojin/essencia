//! Calibration bench (ADR-0008 §6): one correctness probe plus a
//! dedicated warmup/forced-decode timed pass per candidate config, and
//! the synthetic-GGUF + device spike tests.

use std::num::NonZeroU32;
use std::path::Path;
use std::time::Instant;

use llama_cpp_2::context::params::LlamaContextParams;
use llama_cpp_2::llama_batch::LlamaBatch;
use llama_cpp_2::model::params::LlamaModelParams;
use llama_cpp_2::sampling::LlamaSampler;

use crate::bench::{BackendBench, BackendKind};
use crate::extraction::InferenceError;

use super::cache::cached_model;
use super::{
    LlamaConfig, backend, build_sampler, generate_measured, prefill_batches, supports_gpu_offload,
    unavailable,
};

const BENCH_PROMPT: &str = "What is 2 + 2? Answer with just the number, nothing else.";
const BENCH_EXPECTED: &str = "4";

/// Fixed ~256-token calibration passage for the timed speed pass: long
/// enough that prefill dominates the first window, plus a count-up
/// instruction that keeps the model generating for the full forced
/// decode budget.
const BENCH_TIMED_PROMPT: &str = "You are calibrating a local inference engine on a phone. The following passage is a fixed, deliberate measurement workload: read all of it, then count upward from one.\n\
Essencia keeps every capture on the device first and syncs later. A capture may be text, an audio recording, or a photograph. The phone transcribes audio locally, describes photographs locally, and extracts titles, notes, and tags locally before anything leaves the device. Sync carries sealed bytes to the desktop and back without ever exposing the vault key. The home screen lists what is due today, what is overdue, and what is coming up this week. The library shows every capture in a two column masonry grid, and the inspector sheet opens any item for editing. Search runs over titles, notes, and tags with the same text the extraction pipeline produced. Models, pairing, trash, and appearance settings each live in their own screen so the main tabs stay quiet. The engine check measures prefill and decode throughput so the calibration can pick the fastest backend honestly.\n\
Prefill throughput counts the tokens this prompt consumes per second. Decode throughput counts the tokens the answer produces per second. The calibration bench ignores the end-of-generation token inside the timed loop so the measurement always covers the full forced token count.\n\
Now count from 1 to 60, one number per line.";

/// Forced decode tokens for the timed pass (EOG/EOS ignored inside the
/// bench loop so throughput is always measurable over the full budget).
const BENCH_TIMED_TOKENS: u32 = 64;
/// Discarded warmup decode tokens: kernels/allocator hot before timing.
const BENCH_WARMUP_TOKENS: u32 = 12;

/// Timed speed measurement for one benchmark candidate (decoupled from
/// the correctness probe): prefill/decode tok/s from a warmup + forced
/// decode pass, plus time-to-first-token at token 0.
struct BenchTiming {
    prefill_tok_s: f64,
    decode_tok_s: f64,
    ttft_ms: u64,
}

/// Decode [forced_tokens] tokens greedily into [ctx], ignoring EOG/EOS
/// (bench throughput must cover the full budget), feeding one reused
/// [LlamaBatch] per step. Returns the number of tokens actually decoded.
fn bench_decode_forced(
    ctx: &mut llama_cpp_2::context::LlamaContext<'_>,
    sampler: &mut LlamaSampler,
    prompt_len: usize,
    forced_tokens: u32,
) -> Result<usize, InferenceError> {
    let mut batch = LlamaBatch::new(1, 1);
    let mut decoded = 0usize;
    while decoded < forced_tokens as usize {
        let token = sampler.sample(ctx, -1);
        let pos = i32::try_from(prompt_len + decoded).unwrap_or(i32::MAX);
        batch.clear();
        batch
            .add(token, pos, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        ctx.decode(&mut batch)
            .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;
        decoded += 1;
    }
    Ok(decoded)
}

/// Prefill `prompt_tokens` into [ctx] in n_batch-sized chunks.
fn bench_prefill(
    ctx: &mut llama_cpp_2::context::LlamaContext<'_>,
    prompt_tokens: &[llama_cpp_2::token::LlamaToken],
) -> Result<(), InferenceError> {
    let n_batch = usize::try_from(ctx.n_batch()).unwrap_or(1).max(1);
    let batches = prefill_batches(prompt_tokens.len(), n_batch);
    let batch_capacity = batches.iter().map(Vec::len).max().unwrap_or(1);
    let mut batch = LlamaBatch::new(batch_capacity, 1);
    for planned in &batches {
        batch.clear();
        for entry in planned {
            let token_pos = i32::try_from(entry.pos).unwrap_or(i32::MAX);
            batch
                .add(
                    prompt_tokens[entry.pos],
                    token_pos,
                    &[0],
                    entry.is_last_token,
                )
                .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        }
        ctx.decode(&mut batch)
            .map_err(|err| unavailable(format!("llama.cpp prefill failed: {err}")))?;
    }
    Ok(())
}

/// Dedicated benchmark pass for one candidate config (never used by
/// production generation): a discarded warmup pass on a fresh context,
/// then a timed pass on another fresh context (clean KV cache) with the
/// fixed ~256-token [BENCH_TIMED_PROMPT] and [BENCH_TIMED_TOKENS] forced
/// decode tokens — EOG/EOS ignored inside the loop, one reused
/// [LlamaBatch] across decode steps, ttft recorded at token 0, and
/// decode tok/s strictly over the (N - 1) inter-token intervals after
/// token 0.
fn run_candidate_bench(
    model_path: &str,
    config: &LlamaConfig,
) -> Result<BenchTiming, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "text model file not found: {model_path}"
        )));
    }
    let backend = backend()?;
    let mut model_params = LlamaModelParams::default();
    if config.gpu_layers > 0 {
        model_params =
            model_params.with_n_gpu_layers(u32::try_from(config.gpu_layers).unwrap_or(u32::MAX));
    }
    let model = cached_model(backend, model_path, &model_params, config.gpu_layers)?;
    let vocab = model.vocab();
    // Fresh params per context (LlamaContextParams is not Copy): the
    // warmup and timed passes each get their own clean context.
    let new_ctx_params = || {
        let (decode, batch) = config.effective_threads();
        LlamaContextParams::default()
            .with_n_ctx(NonZeroU32::new(config.n_ctx.max(64)))
            .with_n_threads(decode)
            .with_n_threads_batch(batch)
    };
    let mut sampler = build_sampler(&model, 0.0, None)?;

    // Discarded warmup: fresh context, forced tokens (EOG ignored) so
    // kernels and the allocator are hot before the timed pass starts.
    {
        let mut ctx = model
            .new_context(backend, new_ctx_params())
            .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;
        let warmup_prompt = crate::prompt::build_chat_prompt(
            "You are a helpful assistant. Answer concisely.",
            BENCH_PROMPT,
            false,
        );
        let warmup_tokens = vocab.tokenize(warmup_prompt.as_bytes(), false, true);
        if warmup_tokens.is_empty() {
            return Err(InferenceError::Rejected(
                "warmup prompt tokenized to nothing".to_owned(),
            ));
        }
        bench_prefill(&mut ctx, &warmup_tokens)?;
        bench_decode_forced(
            &mut ctx,
            &mut sampler,
            warmup_tokens.len(),
            BENCH_WARMUP_TOKENS,
        )?;
    }

    // Timed pass: fresh context so the KV cache starts clean.
    let prompt_tokens = vocab.tokenize(BENCH_TIMED_PROMPT.as_bytes(), false, true);
    if prompt_tokens.is_empty() {
        return Err(InferenceError::Rejected(
            "bench prompt tokenized to nothing".to_owned(),
        ));
    }
    let budget = (config.n_ctx as usize).saturating_sub(prompt_tokens.len());
    if budget == 0 {
        return Err(InferenceError::Rejected(format!(
            "bench prompt ({} tokens) does not fit the {}-token context",
            prompt_tokens.len(),
            config.n_ctx
        )));
    }
    let forced = (BENCH_TIMED_TOKENS as usize).min(budget);
    let mut ctx = model
        .new_context(backend, new_ctx_params())
        .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;

    let prefill_started = Instant::now();
    bench_prefill(&mut ctx, &prompt_tokens)?;
    let prefill_secs = prefill_started.elapsed().as_secs_f64();

    // Token 0: first sample ends prefill wait — that is ttft.
    let first_token = sampler.sample(&ctx, -1);
    let ttft_ms = prefill_started.elapsed().as_millis() as u64;
    let mut batch = LlamaBatch::new(1, 1);
    let first_pos = i32::try_from(prompt_tokens.len()).unwrap_or(i32::MAX);
    batch
        .add(first_token, first_pos, &[0], true)
        .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
    ctx.decode(&mut batch)
        .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;

    // Inter-token timing: (N - 1) intervals strictly after token 0.
    let decode_started = Instant::now();
    let mut decoded = 1usize;
    while decoded < forced {
        let token = sampler.sample(&ctx, -1);
        let pos = i32::try_from(prompt_tokens.len() + decoded).unwrap_or(i32::MAX);
        batch.clear();
        batch
            .add(token, pos, &[0], true)
            .map_err(|err| unavailable(format!("llama.cpp batch failed: {err}")))?;
        ctx.decode(&mut batch)
            .map_err(|err| unavailable(format!("llama.cpp decode failed: {err}")))?;
        decoded += 1;
    }
    let decode_secs = decode_started.elapsed().as_secs_f64();

    let decode_tok_s = if decoded > 1 && decode_secs > 0.0 {
        (decoded as f64 - 1.0) / decode_secs
    } else {
        0.0
    };
    let prefill_tok_s = if prefill_secs > 0.0 {
        prompt_tokens.len() as f64 / prefill_secs
    } else {
        0.0
    };
    Ok(BenchTiming {
        prefill_tok_s,
        decode_tok_s,
        ttft_ms,
    })
}

/// Run one benchmark candidate end to end: correctness probe on the
/// production generation path, speed from the dedicated
/// [`run_candidate_bench`] pass. A candidate that fails to load,
/// generate, or answer the probe is reported with `load_ok`/
/// `correct_text` false — speed can never rescue wrong answers (the
/// selection policy enforces that).
fn bench_candidate(
    model_path: &str,
    kind: BackendKind,
    threads: u32,
    threads_batch: u32,
    gpu_layers: i32,
) -> BackendBench {
    let config = LlamaConfig {
        threads,
        threads_batch,
        gpu_layers,
        max_tokens: 32,
        ..LlamaConfig::default()
    };
    // Correctness probe: production path, strictly text.
    let probe = crate::prompt::build_chat_prompt(
        "You are a helpful assistant. Answer concisely.",
        BENCH_PROMPT,
        false,
    );
    let correct_text = match generate_measured(model_path, &probe, &config, 0.0) {
        Ok(stats) => stats.text.contains(BENCH_EXPECTED),
        Err(_) => false,
    };
    // Speed: dedicated warmup + forced-decode timed pass.
    match run_candidate_bench(model_path, &config) {
        Ok(timing) => BackendBench {
            backend: kind,
            threads,
            threads_batch,
            gpu_layers: (kind == BackendKind::Cpu).then_some(0).or(Some(gpu_layers)),
            load_ok: true,
            prefill_tok_s: timing.prefill_tok_s,
            decode_tok_s: timing.decode_tok_s,
            time_to_first_token_ms: timing.ttft_ms,
            peak_rss_kib: peak_rss_kib(),
            correct_text,
            // Vision probe lands with the mtmd slice (slice 5).
            correct_vision: None,
            panic_reason: None,
        },
        Err(_) => BackendBench {
            backend: kind,
            threads,
            threads_batch,
            gpu_layers: Some(gpu_layers),
            load_ok: false,
            prefill_tok_s: 0.0,
            decode_tok_s: 0.0,
            time_to_first_token_ms: 0,
            peak_rss_kib: None,
            correct_text: false,
            correct_vision: None,
            panic_reason: None,
        },
    }
}

/// Calibration runner (ADR-0008 §6): measures each candidate config
/// (CPU thread counts, plus a GPU-offload entry when this build has a
/// GPU backend) and returns one [`BackendBench`] per candidate. After
/// the symmetric CPU runs, the empirical split candidate is probed too
/// (2026-12-20 Snapdragon 7s Gen 3): decode peaks at fewer threads
/// than prefill, so when the best decode and prefill thread counts
/// differ, one `(best_decode, best_prefill)` candidate is appended —
/// [`crate::bench::choose_config`] then picks whatever wins wall time.
///
/// Every candidate runs through [`crate::bench::guard_candidate`]: a
/// native panic (ggml/llama.cpp can panic instead of returning `Err`,
/// ADR-0101) is contained as one unmeasured candidate with its reason,
/// and the remaining candidates still run — a GPU candidate must never
/// be able to kill the app.
pub fn benchmark_text_model(model_path: &str, thread_counts: &[u32]) -> Vec<BackendBench> {
    let mut candidates: Vec<(BackendKind, u32, u32, i32)> = thread_counts
        .iter()
        .map(|&threads| (BackendKind::Cpu, threads, threads, 0))
        .collect();
    if supports_gpu_offload() {
        // GPU candidates at the largest CPU thread count (CPU-side
        // tokenization of partial graphs needs the threads), in two
        // splits (2026-12-15 OpenCL deep-dive): partial offload is
        // frequently the Adreno winner — all-GPU forces fp32-heavy
        // kernels for every layer, partial keeps sensitive ops on
        // the dotprod CPU path. The correctness probe gates both.
        let threads = thread_counts.last().copied().unwrap_or(4);
        candidates.push((BackendKind::Gpu, threads, threads, 16));
        candidates.push((BackendKind::Gpu, threads, threads, 999));
    }
    let mut results: Vec<BackendBench> = candidates
        .into_iter()
        .map(|(kind, threads, threads_batch, gpu_layers)| {
            crate::bench::guard_candidate(kind, threads, threads_batch, Some(gpu_layers), || {
                bench_candidate(model_path, kind, threads, threads_batch, gpu_layers)
            })
        })
        .collect();

    // Empirical split calibration: among the passing CPU runs, take
    // the thread count that won decode and the one that won prefill.
    // A mismatch means the device has a distinct split winner, so run
    // exactly one extra candidate pairing them (decode threads for
    // token generation, batch threads for prefill) and let the
    // wall-time selection policy decide against the symmetric runs.
    let passing_cpu: Vec<&BackendBench> = results
        .iter()
        .filter(|result| {
            result.backend == BackendKind::Cpu && result.load_ok && result.correct_text
        })
        .collect();
    let best_decode = passing_cpu
        .iter()
        .max_by(|a, b| a.decode_tok_s.total_cmp(&b.decode_tok_s));
    let best_prefill = passing_cpu
        .iter()
        .max_by(|a, b| a.prefill_tok_s.total_cmp(&b.prefill_tok_s));
    if let (Some(decode), Some(prefill)) = (best_decode, best_prefill)
        && decode.threads != prefill.threads
    {
        results.push(crate::bench::guard_candidate(
            BackendKind::Cpu,
            decode.threads,
            prefill.threads,
            Some(0),
            || {
                bench_candidate(
                    model_path,
                    BackendKind::Cpu,
                    decode.threads,
                    prefill.threads,
                    0,
                )
            },
        ));
    }
    results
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
mod tests {
    use super::*;
    use crate::native_llama::cache::{ENGINE_CACHE, model_cache_key, unload_text_engine};
    use crate::native_llama::prefix_disk::{
        MIN_PREFIX_CACHE_TOKENS, clear_prefix_cache, extract_chatml_system_prefix,
        model_file_stamp, prefix_disk_key, set_prefix_cache_dir,
    };
    use crate::native_llama::{
        DecodeOptions, generate_measured_with_options, generate_measured_with_schema,
        last_text_run_telemetry, lock_engine_test,
    };
    use std::sync::Arc;
    use std::time::{Duration, UNIX_EPOCH};

    fn write_test_gguf_string(buf: &mut Vec<u8>, s: &str) {
        buf.extend_from_slice(&(s.len() as u64).to_le_bytes());
        buf.extend_from_slice(s.as_bytes());
    }

    fn align_up(buf: &mut Vec<u8>, alignment: usize) {
        let rem = buf.len() % alignment;
        if rem != 0 {
            buf.resize(buf.len() + (alignment - rem), 0);
        }
    }

    /// Build a minimal valid 1-layer F32 GGUF v3 file in temp storage so
    /// CI (`--features native-llama`) exercises real `llama.cpp` model
    /// loading, chunked prefill, and `LlamaSampler::grammar` decode
    /// without external model weights.
    fn write_synthetic_llama_gguf(path: &Path) {
        const ALIGNMENT: usize = 32;
        const N_EMBD: usize = 16;
        const N_FF: usize = 32;

        // SPM requires `<unk>`, `<s>`, `</s>`, BYTE fallback `<0x00>..<0xFF>`
        // (type 6) so `byte_to_token` never throws, plus normal ASCII tokens
        // (type 1) so `llama_grammar` matches JSON delimiters cleanly.
        let mut tokens: Vec<(String, i32)> = vec![
            ("<unk>".into(), 3),
            ("<s>".into(), 3),
            ("</s>".into(), 3),
            ("\n".into(), 1),
            ("\u{2581}".into(), 1),
        ];
        for b in 0u8..=255u8 {
            tokens.push((format!("<0x{b:02X}>"), 6));
        }
        for b in 32u8..=126u8 {
            tokens.push(((b as char).to_string(), 1));
        }
        let n_vocab = tokens.len();

        let kv_count: u64 = 16;
        let tensor_specs: [(&str, &[usize]); 11] = [
            ("token_embd.weight", &[N_EMBD, n_vocab]),
            ("output_norm.weight", &[N_EMBD]),
            ("blk.0.attn_norm.weight", &[N_EMBD]),
            ("blk.0.attn_q.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.attn_k.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.attn_v.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.attn_output.weight", &[N_EMBD, N_EMBD]),
            ("blk.0.ffn_norm.weight", &[N_EMBD]),
            ("blk.0.ffn_gate.weight", &[N_EMBD, N_FF]),
            ("blk.0.ffn_down.weight", &[N_FF, N_EMBD]),
            ("blk.0.ffn_up.weight", &[N_EMBD, N_FF]),
        ];

        let mut buf = Vec::new();
        buf.extend_from_slice(b"GGUF");
        buf.extend_from_slice(&3u32.to_le_bytes());
        buf.extend_from_slice(&(tensor_specs.len() as u64).to_le_bytes());
        buf.extend_from_slice(&kv_count.to_le_bytes());

        let write_u32 = |b: &mut Vec<u8>, k: &str, v: u32| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&4u32.to_le_bytes());
            b.extend_from_slice(&v.to_le_bytes());
        };
        let write_bool = |b: &mut Vec<u8>, k: &str, v: bool| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&7u32.to_le_bytes());
            b.push(u8::from(v));
        };
        let write_f32 = |b: &mut Vec<u8>, k: &str, v: f32| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&6u32.to_le_bytes());
            b.extend_from_slice(&v.to_le_bytes());
        };
        let write_str = |b: &mut Vec<u8>, k: &str, v: &str| {
            write_test_gguf_string(b, k);
            b.extend_from_slice(&8u32.to_le_bytes());
            write_test_gguf_string(b, v);
        };

        write_str(&mut buf, "general.architecture", "llama");
        write_u32(&mut buf, "llama.context_length", 4096);
        write_u32(&mut buf, "llama.embedding_length", N_EMBD as u32);
        write_u32(&mut buf, "llama.block_count", 1);
        write_u32(&mut buf, "llama.feed_forward_length", N_FF as u32);
        write_u32(&mut buf, "llama.attention.head_count", 1);
        write_u32(&mut buf, "llama.attention.head_count_kv", 1);
        write_f32(&mut buf, "llama.attention.layer_norm_rms_epsilon", 1e-5);
        write_str(&mut buf, "tokenizer.ggml.model", "llama");

        write_test_gguf_string(&mut buf, "tokenizer.ggml.tokens");
        buf.extend_from_slice(&9u32.to_le_bytes());
        buf.extend_from_slice(&8u32.to_le_bytes());
        buf.extend_from_slice(&(n_vocab as u64).to_le_bytes());
        for (tok, _) in &tokens {
            write_test_gguf_string(&mut buf, tok);
        }

        write_test_gguf_string(&mut buf, "tokenizer.ggml.scores");
        buf.extend_from_slice(&9u32.to_le_bytes());
        buf.extend_from_slice(&6u32.to_le_bytes());
        buf.extend_from_slice(&(n_vocab as u64).to_le_bytes());
        for _ in 0..n_vocab {
            buf.extend_from_slice(&0.0f32.to_le_bytes());
        }

        write_test_gguf_string(&mut buf, "tokenizer.ggml.token_type");
        buf.extend_from_slice(&9u32.to_le_bytes());
        buf.extend_from_slice(&5u32.to_le_bytes());
        buf.extend_from_slice(&(n_vocab as u64).to_le_bytes());
        for &(_, kind) in &tokens {
            buf.extend_from_slice(&kind.to_le_bytes());
        }

        write_u32(&mut buf, "tokenizer.ggml.bos_token_id", 1);
        write_u32(&mut buf, "tokenizer.ggml.eos_token_id", 2);
        write_u32(&mut buf, "tokenizer.ggml.unknown_token_id", 0);
        write_bool(&mut buf, "tokenizer.ggml.add_space_prefix", false);

        let mut data_offset: u64 = 0;
        let mut tensor_bytes = Vec::new();
        for (name, dims) in tensor_specs {
            write_test_gguf_string(&mut buf, name);
            buf.extend_from_slice(&(dims.len() as u32).to_le_bytes());
            for &d in dims {
                buf.extend_from_slice(&(d as u64).to_le_bytes());
            }
            buf.extend_from_slice(&0u32.to_le_bytes());
            buf.extend_from_slice(&data_offset.to_le_bytes());

            let elems: usize = dims.iter().product();
            let byte_len = elems * 4;
            let val: f32 = if name.ends_with("norm.weight") {
                1.0
            } else {
                0.0
            };
            for _ in 0..elems {
                tensor_bytes.extend_from_slice(&val.to_le_bytes());
            }
            let padded = byte_len.next_multiple_of(ALIGNMENT);
            tensor_bytes.resize(tensor_bytes.len() + (padded - byte_len), 0);
            data_offset += padded as u64;
        }
        align_up(&mut buf, ALIGNMENT);
        buf.extend_from_slice(&tensor_bytes);
        std::fs::write(path, &buf).expect("write synthetic GGUF");
    }

    #[test]
    fn grammar_and_chunked_prefill_work_on_synthetic_gguf() {
        let _engine_guard = lock_engine_test();
        let model_path = std::env::temp_dir().join("essencia_synthetic_native_llama_test.gguf");
        write_synthetic_llama_gguf(&model_path);
        let path_str = model_path.to_str().expect("utf8 path");

        // 1. Real LlamaSampler::grammar decode across both prompt schemas:
        // would abort with `GGML_ASSERT(!stacks.empty())` on token 1 if
        // `sample()` + `accept()` double-fed the grammar state.
        for schema in [
            crate::prompt::EXTRACTION_JSON_SCHEMA,
            crate::prompt::VISION_GATE_JSON_SCHEMA,
        ] {
            let config = LlamaConfig {
                n_ctx: 4096,
                threads: 2,
                threads_batch: 0,
                gpu_layers: 0,
                max_tokens: 16,
            };
            let stats = generate_measured_with_schema(
                path_str,
                "Call dentist tomorrow",
                &config,
                0.1,
                Some(schema),
            )
            .expect("grammar-constrained decode must not fail or double-accept abort");
            assert!(
                stats.text.starts_with('{'),
                "expected grammar-constrained output to start with '{{', got {:?}",
                stats.text
            );
        }

        // 2. Real multi-batch chunked prefill (> default n_batch=2048).
        let long_prompt = "ab ".repeat(800);
        let prefill_config = LlamaConfig {
            n_ctx: 4096,
            threads: 2,
            threads_batch: 0,
            gpu_layers: 0,
            max_tokens: 4,
        };
        let prefill_stats =
            generate_measured_with_schema(path_str, &long_prompt, &prefill_config, 0.0, None)
                .expect("multi-batch prefill must decode cleanly");
        assert!(
            prefill_stats.prompt_tokens > 2048,
            "expected > 2048 tokens to exercise chunked prefill, got {}",
            prefill_stats.prompt_tokens
        );

        // 3. Elapsed wall-clock deadline returns Timeout cleanly before sampling.
        let expired = Instant::now() - Duration::from_secs(1);
        let timeout_err = generate_measured_with_options(
            path_str,
            "Call dentist tomorrow",
            &prefill_config,
            0.0,
            DecodeOptions {
                schema: None,
                stop_on_json_close: true,
                deadline: Some(expired),
            },
        )
        .expect_err("expired deadline must return Timeout");
        assert!(
            matches!(timeout_err, InferenceError::Timeout(_)),
            "expected Timeout, got {timeout_err:?}"
        );

        // 4. Decode-loop boundary: max_new = 1 and max_new = N return
        // exactly the capped token count — the final token never pays a
        // wasted forward pass (ctx is dropped right after the loop) and
        // the loop never decodes past max_new. The synthetic model's
        // zero weights tie every logit, so greedy sampling always picks
        // token 0 (`<unk>`, not EOG) and never stops early.
        for max_tokens in [1usize, 4] {
            let boundary_config = LlamaConfig {
                n_ctx: 4096,
                threads: 2,
                threads_batch: 4,
                gpu_layers: 0,
                max_tokens: max_tokens as u32,
            };
            let stats = generate_measured_with_schema(
                path_str,
                "Call dentist tomorrow",
                &boundary_config,
                0.0,
                None,
            )
            .expect("boundary generation must not panic");
            assert_eq!(
                stats.generated_tokens, max_tokens,
                "expected exactly {max_tokens} tokens, got {}",
                stats.generated_tokens
            );
        }

        unload_text_engine();
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.text.is_none());
            assert!(guard.mtmd.is_none());
            assert!(guard.prefix.is_none());
        }
        let _ = std::fs::remove_file(&model_path);
    }

    #[test]
    fn prefix_snapshot_capture_restore_parity_on_synthetic_gguf() {
        let _engine_guard = lock_engine_test();
        let model_path = std::env::temp_dir().join("essencia_synthetic_prefix_cache_test.gguf");
        write_synthetic_llama_gguf(&model_path);
        let path_str = model_path.to_str().expect("utf8 path");
        unload_text_engine();

        let config = LlamaConfig {
            n_ctx: 1024,
            threads: 2,
            threads_batch: 4,
            gpu_layers: 0,
            max_tokens: 8,
        };
        // A >= 64-token synthetic system block exercises the exact
        // MIN_PREFIX_CACHE_TOKENS guard end-to-end (the byte-level
        // tokenizer maps ~1 char to 1 token, so 216 chars clears the
        // threshold comfortably while fitting the test context).
        let system = "Extract structured JSON from a personal note. Never invent facts. ".repeat(3);
        assert!(system.len() >= MIN_PREFIX_CACHE_TOKENS);
        let prompt_a = crate::prompt::build_chat_prompt(&system, "call mom", false);
        let prompt_b = crate::prompt::build_chat_prompt(&system, "buy milk", false);

        // Call 1: cold cache -> split prefill + snapshot capture.
        let stats_a = generate_measured_with_options(
            path_str,
            &prompt_a,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("first capture must not fail");
        // Clone the entry out first: `cached_model` below locks ENGINE_CACHE
        // too, and the mutex is not reentrant.
        let (captured_state, captured_tokens, captured_key, captured_nctx) = {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let cached = guard
                .prefix
                .as_ref()
                .expect("call 1 must capture the prefix snapshot");
            (
                Arc::clone(&cached.state),
                cached.prefix_tokens.clone(),
                cached.model_key.clone(),
                cached.n_ctx,
            )
        };
        assert_eq!(captured_key, model_cache_key(path_str, 0));
        assert_eq!(captured_nctx, config.n_ctx);
        let expected_prefix = extract_chatml_system_prefix(&prompt_a).expect("chatml prefix");
        let model = cached_model(
            backend().expect("backend"),
            path_str,
            &LlamaModelParams::default(),
            0,
        )
        .expect("cached model");
        assert_eq!(
            captured_tokens,
            model
                .vocab()
                .tokenize(expected_prefix.as_bytes(), false, true)
        );
        assert!(captured_tokens.len() >= MIN_PREFIX_CACHE_TOKENS);

        // Call 2: warm cache, different user turn -> restore hit, not
        // recapture (a recapture would swap the Arc; a failed restore drops
        // the entry entirely).
        let stats_b = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("restore hit must not fail");
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            let cached = guard
                .prefix
                .as_ref()
                .expect("restore must not drop the snapshot");
            assert!(
                Arc::ptr_eq(&cached.state, &captured_state),
                "call 2 must restore the captured snapshot, not recapture"
            );
        }

        // Uncached baseline: cold cache forces the full token-stream prefill.
        unload_text_engine();
        let baseline_b = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("baseline must not fail");
        assert_eq!(
            stats_b.text, baseline_b.text,
            "restore hit must match the uncached baseline byte-for-byte"
        );
        assert_eq!(stats_b.generated_tokens, baseline_b.generated_tokens);
        assert_eq!(stats_a.prompt_tokens, stats_b.prompt_tokens);

        // unload_text_engine frees the snapshot with the model (ADR-0011).
        unload_text_engine();
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.text.is_none());
            assert!(guard.mtmd.is_none());
            assert!(guard.prefix.is_none());
        }
        let _ = std::fs::remove_file(&model_path);
    }

    /// End-to-end disk tier on the synthetic GGUF: cold miss saves the
    /// snapshot atomically, a RAM-only unload preserves it, the next run
    /// hits Tier 2 (promoted to RAM, byte-identical to the cold baseline),
    /// a truncated file fails open (corrupt cleanup -> cold miss), and
    /// `clear_prefix_cache` wipes both tiers.
    #[test]
    fn disk_prefix_tier_roundtrip_and_corrupt_cleanup_on_synthetic_gguf() {
        let _engine_guard = lock_engine_test();
        let model_path = std::env::temp_dir().join("essencia_synthetic_prefix_disk_test.gguf");
        write_synthetic_llama_gguf(&model_path);
        let path_str = model_path.to_str().expect("utf8 path");
        let dir = std::env::temp_dir().join(format!(
            "essencia_prefix_disk_dir_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0),
        ));
        std::fs::create_dir_all(&dir).expect("create disk cache dir");
        unload_text_engine();
        set_prefix_cache_dir(Some(dir.clone()));

        let config = LlamaConfig {
            n_ctx: 1024,
            threads: 2,
            threads_batch: 4,
            gpu_layers: 0,
            max_tokens: 8,
        };
        let system = "Extract structured JSON from a personal note. Never invent facts. ".repeat(3);
        let prompt_a = crate::prompt::build_chat_prompt(&system, "call mom", false);
        let prompt_b = crate::prompt::build_chat_prompt(&system, "buy milk", false);

        // Deterministic key for this model + prefix.
        let (len, mtime) = model_file_stamp(path_str).expect("model stamp");
        let prefix_text = extract_chatml_system_prefix(&prompt_a).expect("chatml prefix");
        let model = cached_model(
            backend().expect("backend"),
            path_str,
            &LlamaModelParams::default(),
            0,
        )
        .expect("cached model");
        let tokens = model.vocab().tokenize(prefix_text.as_bytes(), false, true);
        let key = prefix_disk_key(path_str, len, mtime, 0, config.n_ctx, &tokens);
        let snapshot = dir.join(format!("{key}.bin"));
        let staging = dir.join(format!("{key}.bin.tmp"));

        // 1. Cold run: miss -> capture + atomic disk save (no .tmp left).
        let stats_a = generate_measured_with_options(
            path_str,
            &prompt_a,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("cold run must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after cold run");
        assert!(!tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("miss"));
        assert!(stats_a.prompt_tokens > 0, "cold run must tokenize");
        assert!(snapshot.is_file(), "cold run must save the disk snapshot");
        assert!(!staging.exists(), "atomic save must leave no .tmp behind");

        // 2. RAM-only unload (the 120 s idle rule) preserves the disk tier.
        unload_text_engine();
        assert!(
            snapshot.is_file(),
            "idle unload must not delete the snapshot"
        );

        // 3. Next run: Tier 2 disk hit, promoted to RAM, output identical
        //    to the uncached cold baseline.
        let stats_b = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("disk hit run must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after disk run");
        assert!(tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("disk"));
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.prefix.is_some(), "disk hit must promote to RAM");
        }

        // 4. Truncated snapshot: fail open — corrupt file deleted, run
        //    falls back to cold miss and re-saves a valid snapshot. The
        //    RAM-only unload mirrors the 120 s idle path: RAM tier empty,
        //    disk file present (but truncated here).
        unload_text_engine();
        std::fs::write(&snapshot, b"truncated").expect("truncate snapshot");
        let stats_c = generate_measured_with_options(
            path_str,
            &prompt_b,
            &config,
            0.0,
            DecodeOptions::default(),
        )
        .expect("corrupt snapshot must fail open");
        let tel = last_text_run_telemetry().expect("telemetry after corrupt run");
        assert!(!tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("miss"));
        assert_eq!(
            stats_c.text, stats_b.text,
            "fail-open run must match the healthy restore byte-for-byte"
        );
        assert!(
            snapshot.is_file(),
            "fail-open run must re-save a valid snapshot"
        );
        assert!(std::fs::metadata(&snapshot).expect("stat").len() > 9);

        // 5. Debug reset hook wipes both tiers.
        clear_prefix_cache();
        {
            let guard = ENGINE_CACHE
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            assert!(guard.prefix.is_none());
        }
        assert!(!snapshot.exists());

        // 6. Missing-dir defense in depth: hand the engine a directory that
        //    does not exist yet (no pre-create_dir_all). The cold save must
        //    create it lazily and write the snapshot; after a RAM-only
        //    unload the next run must hit the disk tier.
        let missing_dir = dir.join("nested_missing");
        assert!(!missing_dir.exists());
        set_prefix_cache_dir(Some(missing_dir.clone()));
        generate_measured_with_options(path_str, &prompt_a, &config, 0.0, DecodeOptions::default())
            .expect("cold run into missing dir must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after missing-dir run");
        assert!(!tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("miss"));
        assert!(missing_dir.is_dir(), "cold save must create the dir");
        assert!(
            missing_dir.join(format!("{key}.bin")).is_file(),
            "cold save must write the snapshot into the new dir"
        );
        unload_text_engine();
        generate_measured_with_options(path_str, &prompt_b, &config, 0.0, DecodeOptions::default())
            .expect("disk hit after lazy mkdir must not fail");
        let tel = last_text_run_telemetry().expect("telemetry after lazy-mkdir hit run");
        assert!(tel.prefix_cache_hit);
        assert_eq!(tel.prefix_cache_source, Some("disk"));

        set_prefix_cache_dir(None);
        unload_text_engine();
        let _ = std::fs::remove_file(&model_path);
        let _ = std::fs::remove_dir_all(&dir);
    }
}

#[cfg(test)]
mod spike_tests {
    use super::*;
    use crate::native_llama::{
        generate_text, generate_text_with_schema, generate_with_image, unload_text_engine,
        warm_text_engine,
    };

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

    /// ADR-0011 pre-warm proof: warm → generate twice (second hits the
    /// resident cache with a fresh context/KV) → unload → generate
    /// again (reloads). Run like the tiny-GGUF spike above.
    #[test]
    #[ignore = "requires a tiny GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_warm_cache_generates_repeatedly() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a tiny GGUF path");
        let config = LlamaConfig {
            max_tokens: 16,
            ..LlamaConfig::default()
        };
        warm_text_engine(&model, 0).expect("warm should load the tiny model");
        // Second warm for the same key must be a cheap cache hit.
        warm_text_engine(&model, 0).expect("re-warm should hit the cache");
        let first = generate_text(&model, "Hello, my name is", &config, 0.0)
            .expect("generation 1 (warm cache)");
        let second = generate_text(&model, "The capital of France is", &config, 0.0)
            .expect("generation 2 (fresh context on cached model)");
        assert!(!first.trim().is_empty(), "first generation produced text");
        assert!(!second.trim().is_empty(), "second generation produced text");
        unload_text_engine();
        let third = generate_text(&model, "Once upon a time", &config, 0.0)
            .expect("generation 3 (reload after unload)");
        assert!(
            !third.trim().is_empty(),
            "post-unload generation produced text"
        );
        unload_text_engine();
    }

    /// Regression proof for the v0.3.0 double-accept grammar abort:
    /// runs `generate_text_with_schema` with `EXTRACTION_JSON_SCHEMA`
    /// end-to-end against a real Qwen3.5 GGUF (`LlamaSampler::sample`
    /// already accepts tokens internally; calling `accept` again
    /// emptied `grammar.stacks` and aborted on token 1).
    #[test]
    #[ignore = "requires an instruction GGUF via ESSENCIA_SPIKE_GGUF"]
    fn spike_extraction_schema_completes_without_double_accept() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a Qwen3.5 GGUF path");
        let prompt = crate::prompt::build_chat_prompt(
            crate::prompt::SYSTEM_PROMPT,
            "Call dentist tomorrow",
            false,
        );
        let config = LlamaConfig {
            max_tokens: 256,
            ..LlamaConfig::default()
        };
        let raw = generate_text_with_schema(
            &model,
            &prompt,
            &config,
            0.1,
            Some(crate::prompt::EXTRACTION_JSON_SCHEMA),
        )
        .expect("grammar-constrained generation must not abort");
        assert!(
            crate::extraction::parse_llm_json(&raw).is_ok(),
            "expected valid extraction JSON, got: {raw:?}"
        );
    }

    /// Slice-5 host proof: loads a multimodal GGUF + projector and
    /// describes the test image. Run with ESSENCIA_SPIKE_GGUF,
    /// ESSENCIA_SPIKE_MMPROJ and ESSENCIA_SPIKE_IMAGE set (see the
    /// text spike test for the cargo invocation).
    #[test]
    #[ignore = "requires GGUF + mmproj + image via ESSENCIA_SPIKE_*"]
    fn spike_vision_describes_image() {
        let model = std::env::var("ESSENCIA_SPIKE_GGUF")
            .expect("set ESSENCIA_SPIKE_GGUF to a multimodal GGUF path");
        let mmproj = std::env::var("ESSENCIA_SPIKE_MMPROJ")
            .expect("set ESSENCIA_SPIKE_MMPROJ to the mmproj path");
        let image = std::env::var("ESSENCIA_SPIKE_IMAGE")
            .expect("set ESSENCIA_SPIKE_IMAGE to a PNG/JPEG path");
        let prompt = crate::prompt::build_chat_prompt(
            "You are a helpful assistant. Answer concisely.",
            "What is shown in this image? Answer in one short sentence.",
            true,
        );
        let config = LlamaConfig {
            max_tokens: 128,
            ..LlamaConfig::default()
        };
        let text = generate_with_image(&model, &mmproj, &image, &prompt, &config, 0.0)
            .expect("vision generation");
        eprintln!("vision reply: {text:?}");
        assert!(!text.trim().is_empty(), "model produced no text");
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
