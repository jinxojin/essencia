//! Disk tier + capture of the SYSTEM_PROMPT prefix snapshot: ChatML
//! prefix extraction, deterministic key hashing, and bounded
//! snapshot pruning/IO. Everything here fails open — any error drops
//! through to the cold-miss branch in the text decode path.

use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use llama_cpp_2::token::LlamaToken;

use super::cache::ENGINE_CACHE;

/// Hard schema tag for the disk snapshot format. Fed into the cache key,
/// so a format change invalidates every older `.bin` file by construction.
const PREFIX_DISK_SCHEMA_V1: &str = "PREFIX_DISK_SCHEMA_V1";

/// Pinned llama-cpp-2 binding version tag (bump together with the
/// dependency): a binding change can alter the state-file layout, and the
/// tag in the key guarantees an old file is never loaded across it.
const LLAMA_CPP_2_VERSION_TAG: &str = "0.1.161";

/// Disk snapshots kept after a successful save: the most recent N `.bin`
/// files (older ones pruned). Two is plenty — one per active model key.
pub(crate) const PREFIX_DISK_KEEP_FILES: usize = 2;

/// Smallest tokenized system block worth snapshotting. Tiny prompts (the
/// `2 + 2` bench probe and similar) stay below this so they never evict the
/// real SYSTEM_PROMPT snapshot.
pub(crate) const MIN_PREFIX_CACHE_TOKENS: usize = 64;

/// Extract the cacheable ChatML system block: everything from the prompt
/// start through the `<|im_end|>\n<|im_start|>user\n` marker that opens the
/// user turn (inclusive). `None` when the prompt does not open with a system
/// block or carries no user-turn marker.
pub(crate) fn extract_chatml_system_prefix(prompt: &str) -> Option<&str> {
    const SYSTEM_OPEN: &str = "<|im_start|>system\n";
    const USER_TURN_OPEN: &str = "<|im_end|>\n<|im_start|>user\n";
    let rest = prompt.strip_prefix(SYSTEM_OPEN)?;
    let idx = rest.find(USER_TURN_OPEN)?;
    Some(&prompt[..SYSTEM_OPEN.len() + idx + USER_TURN_OPEN.len()])
}

// -- Disk tier of the SYSTEM_PROMPT prefix cache --------------------------
//
// Tier 2 underneath the RAM snapshot: after a cold prefix prefill the
// captured state is saved to `<prefix_cache_dir>/<key>.bin` with the safe
// llama-cpp-2 file APIs (`state_seq_save_file` / `state_seq_load_file` —
// zero unsafe here), so a process restart (or the 120 s idle unload, which
// is RAM-only by design) reloads the prefix in milliseconds instead of
// re-prefilling the whole system block. Everything fails open: any error,
// mismatch, or missing file drops through to the cold-miss branch.

/// Dual-seed 64-bit FNV-1a over `input`: two independent streams (different
/// offset bases and primes) combined into a 128-bit key. Deterministic,
/// allocation-light, stdlib-only — no hash dependency.
fn fnv1a_pair(input: &[u8]) -> (u64, u64) {
    const PRIME_A: u64 = 0x0000_0100_0000_01B3;
    const OFFSET_A: u64 = 0xcbf2_9ce4_8422_2325;
    const PRIME_B: u64 = 0x0000_0001_0000_0119;
    const OFFSET_B: u64 = 0x9e37_79b9_7f4a_7c15;
    let mut h1 = OFFSET_A;
    let mut h2 = OFFSET_B;
    for byte in input {
        h1 ^= u64::from(*byte);
        h1 = h1.wrapping_mul(PRIME_A);
        h2 ^= u64::from(*byte);
        h2 = h2.wrapping_mul(PRIME_B);
    }
    (h1, h2)
}

/// Deterministic disk snapshot key (32 hex chars = dual 64-bit FNV-1a):
/// schema tag + binding version tag + canonical model path + file length +
/// mtime + gpu_layers + n_ctx + the exact prefix token slice. Pure — the
/// invalidation tests below pin every input.
pub(crate) fn prefix_disk_key(
    model_path: &str,
    model_len: u64,
    model_mtime_nanos: u128,
    gpu_layers: i32,
    n_ctx: u32,
    prefix_tokens: &[LlamaToken],
) -> String {
    let mut input: Vec<u8> = Vec::with_capacity(128 + prefix_tokens.len() * 4);
    input.extend_from_slice(PREFIX_DISK_SCHEMA_V1.as_bytes());
    input.push(0);
    input.extend_from_slice(LLAMA_CPP_2_VERSION_TAG.as_bytes());
    input.push(0);
    input.extend_from_slice(model_path.as_bytes());
    input.push(0);
    input.extend_from_slice(&model_len.to_le_bytes());
    input.extend_from_slice(&model_mtime_nanos.to_le_bytes());
    input.extend_from_slice(&gpu_layers.to_le_bytes());
    input.extend_from_slice(&n_ctx.to_le_bytes());
    input.push(0);
    for token in prefix_tokens {
        input.extend_from_slice(&token.0.to_le_bytes());
    }
    let (h1, h2) = fnv1a_pair(&input);
    format!("{h1:016x}{h2:016x}")
}

/// Length + mtime (nanos since epoch) of the model file: two of the key
/// inputs that must change whenever the GGUF on disk changes. `None` when
/// the file cannot be stat'ed (fail-open: caller skips the disk tier).
pub(crate) fn model_file_stamp(model_path: &str) -> Option<(u64, u128)> {
    let meta = std::fs::metadata(model_path).ok()?;
    let mtime = meta
        .modified()
        .ok()?
        .duration_since(UNIX_EPOCH)
        .ok()?
        .as_nanos();
    Some((meta.len(), mtime))
}

/// Both file names the disk tier owns for one key: the snapshot itself and
/// the atomic-write staging file (`<key>.bin.tmp` renamed onto `<key>.bin`).
fn prefix_snapshot_files(dir: &Path, key: &str) -> [PathBuf; 2] {
    let bin = dir.join(format!("{key}.bin"));
    let tmp = dir.join(format!("{key}.bin.tmp"));
    [bin, tmp]
}

/// Delete one key's snapshot + staging file. Used on every fail-open path
/// (corrupt/truncated/mismatched file) and by [`clear_prefix_cache`].
pub(crate) fn remove_prefix_snapshot_files(dir: &Path, key: &str) {
    for file in prefix_snapshot_files(dir, key) {
        let _ = std::fs::remove_file(&file);
    }
}

/// Prune the disk tier down to the `keep` most recent `.bin` snapshots
/// (mtime, filename tie-break for determinism). Staging `.tmp` files are
/// never counted. Best-effort: pruning failures are ignored — the next
/// save prunes again.
pub(crate) fn prune_prefix_snapshots(dir: &Path, keep: usize) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    let mut snaps: Vec<(PathBuf, std::time::SystemTime)> = Vec::new();
    for entry in entries.flatten() {
        let path = entry.path();
        if path.extension().and_then(|e| e.to_str()) != Some("bin") {
            continue;
        }
        let mtime = entry
            .metadata()
            .and_then(|m| m.modified())
            .unwrap_or(UNIX_EPOCH);
        snaps.push((path, mtime));
    }
    if snaps.len() <= keep {
        return;
    }
    snaps.sort_by(|(a_path, a_mtime), (b_path, b_mtime)| {
        b_mtime.cmp(a_mtime).then_with(|| a_path.cmp(b_path))
    });
    for (path, _) in snaps.into_iter().skip(keep) {
        let _ = std::fs::remove_file(&path);
    }
}

/// Point the disk tier at `dir` (app-owned cache directory; if it does
/// not exist yet, the first snapshot save creates it lazily). `None`
/// disables the disk tier — RAM-only behavior.
pub fn set_prefix_cache_dir(dir: Option<PathBuf>) {
    ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .prefix_cache_dir = dir;
}

/// Debug reset hook (DEBUG_CAPTURE `clear_cache` only): drops the RAM
/// snapshot AND every `.bin`/`.tmp` file under the configured cache dir.
/// Distinct from [`unload_text_engine`](crate::native_llama::unload_text_engine), which is RAM-only by design so
/// the 120 s idle unload preserves the disk snapshot for instant reload.
pub fn clear_prefix_cache() {
    let dir = ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .prefix_cache_dir
        .clone();
    if let Some(dir) = &dir {
        remove_prefix_snapshot_files_in(dir);
    }
    ENGINE_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .prefix = None;
}

/// Delete every `.bin`/`.tmp` snapshot file under `dir` (the debug
/// reset's disk half; best-effort per file).
fn remove_prefix_snapshot_files_in(dir: &Path) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let ok_ext = matches!(
            path.extension().and_then(|e| e.to_str()),
            Some("bin") | Some("tmp")
        );
        if ok_ext && path.is_file() {
            let _ = std::fs::remove_file(&path);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn extract_chatml_system_prefix_matches_system_block_only() {
        // Valid ChatML: everything up to and including the user-turn marker.
        let prompt = "<|im_start|>system\nRULES<|im_end|>\n<|im_start|>user\nbuy milk<|im_end|>\n<|im_start|>assistant\n";
        assert_eq!(
            extract_chatml_system_prefix(prompt),
            Some("<|im_start|>system\nRULES<|im_end|>\n<|im_start|>user\n")
        );
        // extra_instructions appended inside the system block stay cached.
        let with_extra = "<|im_start|>system\nRULES\n\nAdditional user instructions:\nbe terse<|im_end|>\n<|im_start|>user\nhi<|im_end|>\n<|im_start|>assistant\n";
        assert_eq!(
            extract_chatml_system_prefix(with_extra),
            Some(
                "<|im_start|>system\nRULES\n\nAdditional user instructions:\nbe terse<|im_end|>\n<|im_start|>user\n"
            )
        );
        // Missing user-turn marker: nothing cacheable.
        assert_eq!(
            extract_chatml_system_prefix("<|im_start|>system\nRULES<|im_end|>\n"),
            None
        );
        // Not a system prompt at all (bench / raw prompts).
        assert_eq!(extract_chatml_system_prefix("What is 2 + 2?"), None);
        // Production builder round-trip: prefix is exactly the system block,
        // and the remainder starts with the user turn.
        let built = crate::prompt::build_chat_prompt(crate::prompt::SYSTEM_PROMPT, "task", false);
        let prefix = extract_chatml_system_prefix(&built).expect("production prompt extracts");
        assert!(prefix.starts_with("<|im_start|>system\n"));
        assert!(prefix.ends_with("<|im_end|>\n<|im_start|>user\n"));
        assert!(built[prefix.len()..].starts_with("task"));
    }

    /// Disk-tier key hygiene: the deterministic key must change whenever
    /// ANY input changes (model path/len/mtime, gpu_layers, n_ctx, prefix
    /// tokens, schema tag, binding tag) and stay stable for identical
    /// inputs — a stale key can never serve a wrong snapshot.
    #[test]
    fn prefix_disk_key_invalidates_on_every_input() {
        let tokens = vec![LlamaToken(1), LlamaToken(2), LlamaToken(3)];
        let base = prefix_disk_key("/models/a.gguf", 1000, 42, 0, 4096, &tokens);
        assert_eq!(base.len(), 32, "dual 64-bit hex key");
        assert_eq!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 0, 4096, &tokens),
            "identical inputs must hash identically"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/b.gguf", 1000, 42, 0, 4096, &tokens),
            "path"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1001, 42, 0, 4096, &tokens),
            "len"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 43, 0, 4096, &tokens),
            "mtime"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 1, 4096, &tokens),
            "gpu_layers"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 0, 2048, &tokens),
            "n_ctx"
        );
        assert_ne!(
            base,
            prefix_disk_key(
                "/models/a.gguf",
                1000,
                42,
                0,
                4096,
                &[LlamaToken(1), LlamaToken(2), LlamaToken(4)]
            ),
            "token slice"
        );
        assert_ne!(
            base,
            prefix_disk_key("/models/a.gguf", 1000, 42, 0, 4096, &tokens[..2]),
            "token count"
        );
        // Schema + binding tags are hard constants fed into the key:
        // bumping either (format/binding change) invalidates every old
        // `.bin` by construction — pin both values here.
        assert_eq!(PREFIX_DISK_SCHEMA_V1, "PREFIX_DISK_SCHEMA_V1");
        assert_eq!(LLAMA_CPP_2_VERSION_TAG, "0.1.161");
        assert_eq!(PREFIX_DISK_KEEP_FILES, 2);
    }

    /// Bounded pruning: only the `keep` most recent `.bin` files survive;
    /// `.tmp` staging files and other extensions are never counted.
    #[test]
    fn prune_prefix_snapshots_keeps_only_most_recent() {
        let dir = std::env::temp_dir().join(format!(
            "essencia_prune_test_{}_{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0),
        ));
        std::fs::create_dir_all(&dir).expect("create prune test dir");
        let mut names = Vec::new();
        for i in 0..4 {
            let name = format!("snap{i}.bin");
            std::fs::write(dir.join(&name), b"x").expect("write snap");
            names.push(name);
            // Distinct mtimes (tmpfs ns resolution is enough, but sleep
            // makes the ordering assertion deterministic everywhere).
            std::thread::sleep(Duration::from_millis(5));
        }
        std::fs::write(dir.join("stale.bin.tmp"), b"x").expect("write tmp");
        std::fs::write(dir.join("notes.txt"), b"x").expect("write unrelated");
        prune_prefix_snapshots(&dir, 2);
        let mut remaining: Vec<String> = std::fs::read_dir(&dir)
            .expect("read dir")
            .flatten()
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        remaining.sort();
        // Only the two newest `.bin` snapshots survive; the `.tmp` staging
        // file and the unrelated extension are untouched.
        assert_eq!(
            remaining,
            vec![
                "notes.txt".to_owned(),
                "snap2.bin".to_owned(),
                "snap3.bin".to_owned(),
                "stale.bin.tmp".to_owned()
            ],
        );
        // Idempotent: pruning an under-cap dir is a no-op.
        prune_prefix_snapshots(&dir, 2);
        assert_eq!(std::fs::read_dir(&dir).expect("read dir").count(), 4);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
