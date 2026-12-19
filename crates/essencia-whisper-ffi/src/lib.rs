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
//! - `essencia_whisper_free_string(ptr)` frees a returned string.

use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::panic::{AssertUnwindSafe, catch_unwind};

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
    }
}
