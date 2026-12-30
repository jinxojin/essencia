//! Whisper.cpp facade cdylib (ADR-0008 slice 4).
//!
//! whisper.cpp ships as its **own** shared library
//! (`libessencia_whisper.so`) instead of linking into the bridge —
//! llama.cpp and whisper.cpp each bundle a separate ggml copy with
//! identical `ggml_*` symbols, and two copies cannot coexist in one
//! statically-linked binary (spike finding). The bridge dlopens this
//! facade at runtime (`RTLD_LOCAL`); this library's ggml symbols stay
//! scoped to itself (built with hidden visibility), so the two
//! engines never interpose each other.
//!
//! C ABI (plain data only, no Rust types cross the boundary):
//! - `essencia_whisper_abi_version() -> u32`
//! - `essencia_whisper_transcribe(model_path, wav_path, threads)`
//!   returns a malloc-owned C string transcript, or null on any
//!   failure (bad args, missing model, load/transcribe error).
//! - `essencia_whisper_transcribe_with_prompt(model_path, wav_path,
//!   threads, initial_prompt)` — same contract with an optional
//!   NUL-terminated OCR-seeded prompt (nullable; vision-first hand-off).
//! - `essencia_whisper_transcribe_chunked(model_path, wav_path, threads,
//!   initial_prompt, cancel_cb, progress_cb, user_data)` — Meeting Mode
//!   (ADR-0111 Phase 1): decodes in 30 s windows with a 2 s overlap,
//!   skipping silent windows; `cancel_cb` returning true stops the run
//!   (null result, never an error string), `progress_cb` reports windows
//!   finished. Additive: bridges without it keep the legacy symbols.
//! - `essencia_whisper_free_string(ptr)` frees a returned string.

use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::{AssertUnwindSafe, catch_unwind};

/// Meeting Mode cancel hook: called before every decode window with the
/// caller's `user_data`; returning true stops the run (the call then
/// returns null, exactly like any other failure — the bridge knows it
/// asked for the stop and reports cancellation itself).
pub type CancelFn = Option<unsafe extern "C" fn(user_data: *mut std::ffi::c_void) -> bool>;

/// Meeting Mode progress hook: called after every decoded window (silent
/// windows included — they cost a window too) with `(user_data, completed,
/// total)`. `total` is the estimated window count from the WAV header.
pub type ProgressFn =
    Option<unsafe extern "C" fn(user_data: *mut std::ffi::c_void, completed: u64, total: u64)>;

/// ABI version of this facade (bump on signature changes).
#[unsafe(no_mangle)]
pub extern "C" fn essencia_whisper_abi_version() -> u32 {
    1
}

fn c_str_to_string(ptr: *const c_char) -> Option<String> {
    if ptr.is_null() {
        return None;
    }
    // SAFETY: the bridge passes NUL-terminated strings that outlive
    // the call; we copy immediately and never retain the pointer.
    let c_str = unsafe { CStr::from_ptr(ptr) };
    c_str.to_str().ok().map(ToOwned::to_owned)
}

/// Transcribes a WAV file with a whisper.cpp model. Returns an owned
/// C string the caller must free with `essencia_whisper_free_string`,
/// or null on failure. Never panics across the boundary.
#[unsafe(no_mangle)]
pub extern "C" fn essencia_whisper_transcribe(
    model_path: *const c_char,
    wav_path: *const c_char,
    threads: u32,
) -> *mut c_char {
    // Legacy entry point: no OCR-seeded prompt (vision-first hand-off
    // callers use `essencia_whisper_transcribe_with_prompt`).
    transcribe_impl(model_path, wav_path, threads, None)
}

/// Transcribes a WAV file with an optional OCR-seeded initial prompt
/// (vision-first hand-off; `initial_prompt` may be null). Same return
/// contract as `essencia_whisper_transcribe`: an owned C string the
/// caller frees with `essencia_whisper_free_string`, or null on failure.
/// Additive symbol: bridges with only the legacy signature keep working.
///
/// # Safety
/// `model_path`, `wav_path` and `initial_prompt` must be null or point
/// to NUL-terminated C strings valid for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn essencia_whisper_transcribe_with_prompt(
    model_path: *const c_char,
    wav_path: *const c_char,
    threads: u32,
    initial_prompt: *const c_char,
) -> *mut c_char {
    transcribe_impl(
        model_path,
        wav_path,
        threads,
        c_str_to_string(initial_prompt),
    )
}

fn transcribe_impl(
    model_path: *const c_char,
    wav_path: *const c_char,
    threads: u32,
    initial_prompt: Option<String>,
) -> *mut c_char {
    let run = AssertUnwindSafe(|| {
        let model = c_str_to_string(model_path)?;
        let wav = c_str_to_string(wav_path)?;
        if model.is_empty() || wav.is_empty() {
            return None;
        }
        let text = essencia_inference::native_whisper::transcribe_wav_file(
            &model,
            &wav,
            threads,
            initial_prompt.as_deref(),
        )
        .ok()?;
        CString::new(text).ok()
    });
    match catch_unwind(run) {
        Ok(Some(text)) => text.into_raw(),
        _ => std::ptr::null_mut(),
    }
}

/// Meeting Mode (ADR-0111 Phase 1) chunked transcription: decodes the WAV
/// in 30 s windows (2 s overlap), skips silent windows, checks `cancel_cb`
/// before every window, and reports `(completed, total)` windows through
/// `progress_cb`. Same return contract as the legacy symbols: an owned C
/// string the caller frees with `essencia_whisper_free_string`, or null on
/// failure *or* cancellation (the caller asked for the stop, so it reports
/// cancellation itself). Additive symbol: bridges without it keep working
/// through the legacy entries. Never panics across the boundary.
///
/// # Safety
/// `model_path`, `wav_path`, and `initial_prompt` must be null or point to
/// NUL-terminated C strings valid for the duration of the call. `cancel_cb`
/// and `progress_cb` (when not null) must be plain C function pointers safe
/// to call on this thread; `user_data` must outlive the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn essencia_whisper_transcribe_chunked(
    model_path: *const c_char,
    wav_path: *const c_char,
    threads: u32,
    initial_prompt: *const c_char,
    cancel_cb: CancelFn,
    progress_cb: ProgressFn,
    user_data: *mut std::ffi::c_void,
) -> *mut c_char {
    let run = AssertUnwindSafe(|| {
        let model = c_str_to_string(model_path)?;
        let wav = c_str_to_string(wav_path)?;
        if model.is_empty() || wav.is_empty() {
            return None;
        }
        let text = essencia_inference::native_whisper::transcribe_wav_chunked(
            &model,
            &wav,
            threads,
            c_str_to_string(initial_prompt).as_deref(),
            // SAFETY: `cancel_cb`/`user_data` are valid for the call per
            // the contract above; the closure only borrows them here.
            &|| match cancel_cb {
                Some(cb) => unsafe { cb(user_data) },
                None => false,
            },
            // SAFETY: same contract for `progress_cb`.
            Some(&mut |completed: u64, total: u64| {
                if let Some(cb) = progress_cb {
                    // SAFETY: plain C callback, valid for the call.
                    unsafe { cb(user_data, completed, total) };
                }
            }),
        )
        .ok()?;
        CString::new(text).ok()
    });
    match catch_unwind(run) {
        Ok(Some(text)) => text.into_raw(),
        _ => std::ptr::null_mut(),
    }
}

/// Additive Tape Mode diarization entry (ADR-0112 Slice 2): runs chunked
/// whisper transcription with segment timestamps and returns a JSON array
/// (`[{"start_ms":...,"end_ms":...,"text":"..."}]`) owned by the caller
/// (freed with `essencia_whisper_free_string`), or null on failure/cancel.
///
/// # Safety
/// Same contract as `essencia_whisper_transcribe_chunked`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn essencia_whisper_transcribe_chunked_timed(
    model_path: *const c_char,
    wav_path: *const c_char,
    threads: u32,
    initial_prompt: *const c_char,
    cancel_cb: CancelFn,
    progress_cb: ProgressFn,
    user_data: *mut std::ffi::c_void,
) -> *mut c_char {
    let run = AssertUnwindSafe(|| {
        let model = c_str_to_string(model_path)?;
        let wav = c_str_to_string(wav_path)?;
        if model.is_empty() || wav.is_empty() {
            return None;
        }
        let segments = essencia_inference::native_whisper::transcribe_wav_chunked_timed(
            &model,
            &wav,
            threads,
            c_str_to_string(initial_prompt).as_deref(),
            &|| match cancel_cb {
                Some(cb) => unsafe { cb(user_data) },
                None => false,
            },
            Some(&mut |completed: u64, total: u64| {
                if let Some(cb) = progress_cb {
                    unsafe { cb(user_data, completed, total) };
                }
            }),
        )
        .ok()?;
        let json = serde_json::to_string(&segments).ok()?;
        CString::new(json).ok()
    });
    match catch_unwind(run) {
        Ok(Some(json)) => json.into_raw(),
        _ => std::ptr::null_mut(),
    }
}

/// Pre-warms the resident whisper model (ADR-0011). Returns 1 on
/// success, 0 on any failure. Additive symbol: bridges that only know
/// version 1 keep working (they simply never call it).
#[unsafe(no_mangle)]
pub extern "C" fn essencia_whisper_warm(model_path: *const c_char) -> i32 {
    let run = AssertUnwindSafe(|| {
        let model = c_str_to_string(model_path)?;
        if model.is_empty() {
            return None;
        }
        essencia_inference::native_whisper::warm_whisper_model(&model).ok()
    });
    match catch_unwind(run) {
        Ok(Some(())) => 1,
        _ => 0,
    }
}

/// Drops the resident whisper model, freeing its memory (ADR-0011).
#[unsafe(no_mangle)]
pub extern "C" fn essencia_whisper_unload() {
    let run = AssertUnwindSafe(|| {
        essencia_inference::native_whisper::unload_whisper_model();
    });
    let _ = catch_unwind(run);
}

/// Frees a string returned by `essencia_whisper_transcribe`.
/// Null is a no-op.
///
/// # Safety
/// `ptr` must be null or a pointer previously returned by
/// `essencia_whisper_transcribe` that has not been freed yet.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn essencia_whisper_free_string(ptr: *mut c_char) {
    if !ptr.is_null() {
        // SAFETY: ptr came from `essencia_whisper_transcribe`
        // (`CString::into_raw`); taking ownership back drops it once.
        unsafe {
            drop(CString::from_raw(ptr));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    #[test]
    fn abi_version_and_null_safety() {
        assert_eq!(essencia_whisper_abi_version(), 1);
        let result = essencia_whisper_transcribe(std::ptr::null(), std::ptr::null(), 4);
        assert!(result.is_null());
        unsafe { essencia_whisper_free_string(std::ptr::null_mut()) };
        let empty = CString::new("").unwrap();
        let result = essencia_whisper_transcribe(empty.as_ptr(), empty.as_ptr(), 4);
        assert!(result.is_null(), "empty paths must fail cleanly");
        // Prompt-seeded entry point: null model/wav fails cleanly, and a
        // null initial_prompt behaves exactly like the legacy symbol.
        let result = unsafe {
            essencia_whisper_transcribe_with_prompt(
                std::ptr::null(),
                std::ptr::null(),
                4,
                std::ptr::null(),
            )
        };
        assert!(result.is_null());
        let result = unsafe {
            essencia_whisper_transcribe_with_prompt(
                empty.as_ptr(),
                empty.as_ptr(),
                4,
                empty.as_ptr(),
            )
        };
        assert!(result.is_null(), "empty paths must fail cleanly");
        // Chunked Meeting Mode entry: null paths fail cleanly, and a null
        // cancel/progress pair behaves like the legacy symbols.
        let result = unsafe {
            essencia_whisper_transcribe_chunked(
                std::ptr::null(),
                std::ptr::null(),
                4,
                std::ptr::null(),
                None,
                None,
                std::ptr::null_mut(),
            )
        };
        assert!(result.is_null());
        let result = unsafe {
            essencia_whisper_transcribe_chunked(
                empty.as_ptr(),
                empty.as_ptr(),
                4,
                empty.as_ptr(),
                None,
                None,
                std::ptr::null_mut(),
            )
        };
        assert!(result.is_null(), "empty paths must fail cleanly");
        let result = unsafe {
            essencia_whisper_transcribe_chunked_timed(
                std::ptr::null(),
                std::ptr::null(),
                4,
                std::ptr::null(),
                None,
                None,
                std::ptr::null_mut(),
            )
        };
        assert!(result.is_null());
        let result = unsafe {
            essencia_whisper_transcribe_chunked_timed(
                empty.as_ptr(),
                empty.as_ptr(),
                4,
                empty.as_ptr(),
                None,
                None,
                std::ptr::null_mut(),
            )
        };
        assert!(result.is_null(), "empty paths must fail cleanly");
    }
}
