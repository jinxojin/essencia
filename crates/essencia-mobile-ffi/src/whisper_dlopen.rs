//! dlopen facade over the separate whisper.cpp cdylib (ADR-0008
//! slice 4). Two ggml copies cannot link into one binary, so speech
//! transcription reaches `libessencia_whisper.so` through dlopen/dlsym
//! with the additive warm/unload symbols from ADR-0011.

type WhisperTranscribeFn =
    unsafe extern "C" fn(*const libc::c_char, *const libc::c_char, u32) -> *mut libc::c_char;
type WhisperTranscribeWithPromptFn = unsafe extern "C" fn(
    *const libc::c_char,
    *const libc::c_char,
    u32,
    *const libc::c_char,
) -> *mut libc::c_char;
type WhisperCancelFn = unsafe extern "C" fn(*mut libc::c_void) -> bool;
type WhisperProgressFn = unsafe extern "C" fn(*mut libc::c_void, u64, u64);
type WhisperTranscribeChunkedFn = unsafe extern "C" fn(
    *const libc::c_char,
    *const libc::c_char,
    u32,
    *const libc::c_char,
    Option<WhisperCancelFn>,
    Option<WhisperProgressFn>,
    *mut libc::c_void,
) -> *mut libc::c_char;
type WhisperFreeFn = unsafe extern "C" fn(*mut libc::c_char);
type WhisperWarmFn = unsafe extern "C" fn(*const libc::c_char) -> i32;
type WhisperUnloadFn = unsafe extern "C" fn();

struct WhisperFacade {
    transcribe: WhisperTranscribeFn,
    // Optional (additive vision-first symbol): absent in older facades,
    // in which case transcription falls back to the legacy 3-arg entry.
    transcribe_with_prompt: Option<WhisperTranscribeWithPromptFn>,
    // Optional (additive ADR-0111 Phase 1 symbol): absent in older
    // facades, in which case long recordings fall back to the whole-file
    // legacy entry (no windowed cancel/progress).
    transcribe_chunked: Option<WhisperTranscribeChunkedFn>,
    // Optional (additive ADR-0112 Slice 2 symbol): absent in older facades,
    // in which case diarization fails open to untimed transcription.
    transcribe_chunked_timed: Option<WhisperTranscribeChunkedFn>,
    free: WhisperFreeFn,
    // Optional (additive ADR-0011 symbols): absent in older facades.
    warm: Option<WhisperWarmFn>,
    unload: Option<WhisperUnloadFn>,
    // Kept alive for the process lifetime: dlopen handles are never
    // dlclosed here (the functions above must stay mapped).
    _handle: *mut libc::c_void,
}

// The facade function pointers are plain C function pointers; the
// handle is opaque. Sharing the loaded facade across threads is the
// facade's own contract (whisper contexts are created per call).
unsafe impl Send for WhisperFacade {}
unsafe impl Sync for WhisperFacade {}

fn whisper_facade() -> Result<&'static WhisperFacade, essencia_inference::InferenceError> {
    use essencia_inference::InferenceError;
    static FACADE: std::sync::OnceLock<Option<WhisperFacade>> = std::sync::OnceLock::new();
    let facade = FACADE.get_or_init(|| unsafe {
        let lib_path = std::env::var("ESSENCIA_WHISPER_LIB")
            .unwrap_or_else(|_| "libessencia_whisper.so".to_owned());
        let Ok(c_path) = std::ffi::CString::new(lib_path) else {
            return None;
        };
        let handle = libc::dlopen(c_path.as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL);
        if handle.is_null() {
            return None;
        }
        let symbol = |name: &std::ffi::CStr| {
            let ptr = libc::dlsym(handle, name.as_ptr());
            if ptr.is_null() { None } else { Some(ptr) }
        };
        let (Some(transcribe_ptr), Some(free_ptr)) = (
            symbol(c"essencia_whisper_transcribe"),
            symbol(c"essencia_whisper_free_string"),
        ) else {
            return None;
        };
        let warm = symbol(c"essencia_whisper_warm")
            .map(|ptr| std::mem::transmute::<*mut libc::c_void, WhisperWarmFn>(ptr));
        let unload = symbol(c"essencia_whisper_unload")
            .map(|ptr| std::mem::transmute::<*mut libc::c_void, WhisperUnloadFn>(ptr));
        let transcribe_with_prompt =
            symbol(c"essencia_whisper_transcribe_with_prompt").map(|ptr| {
                std::mem::transmute::<*mut libc::c_void, WhisperTranscribeWithPromptFn>(ptr)
            });
        let transcribe_chunked = symbol(c"essencia_whisper_transcribe_chunked")
            .map(|ptr| std::mem::transmute::<*mut libc::c_void, WhisperTranscribeChunkedFn>(ptr));
        let transcribe_chunked_timed = symbol(c"essencia_whisper_transcribe_chunked_timed")
            .map(|ptr| std::mem::transmute::<*mut libc::c_void, WhisperTranscribeChunkedFn>(ptr));
        Some(WhisperFacade {
            transcribe: std::mem::transmute::<*mut libc::c_void, WhisperTranscribeFn>(
                transcribe_ptr,
            ),
            transcribe_with_prompt,
            transcribe_chunked,
            transcribe_chunked_timed,
            free: std::mem::transmute::<*mut libc::c_void, WhisperFreeFn>(free_ptr),
            warm,
            unload,
            _handle: handle,
        })
    });
    facade.as_ref().ok_or_else(|| {
        InferenceError::Unavailable(
            "speech engine library (libessencia_whisper.so) could not be loaded".to_owned(),
        )
    })
}

pub(crate) fn whisper_facade_transcribe(
    model_path: &str,
    wav_path: &str,
    threads: u32,
    initial_prompt: Option<&str>,
) -> Result<String, essencia_inference::InferenceError> {
    use essencia_inference::InferenceError;
    let facade = whisper_facade()?;
    let c_model = std::ffi::CString::new(model_path)
        .map_err(|_| InferenceError::Unavailable("speech model path invalid".to_owned()))?;
    let c_wav = std::ffi::CString::new(wav_path)
        .map_err(|_| InferenceError::Io("audio path invalid".to_owned()))?;
    // Vision-first hand-off: prefer the prompt-seeded symbol when the
    // facade exposes it; older facades fall back to the legacy 3-arg
    // entry (the hint is simply not sent).
    let raw = match (facade.transcribe_with_prompt, initial_prompt) {
        (Some(with_prompt), Some(prompt)) => {
            let Ok(c_prompt) = std::ffi::CString::new(prompt) else {
                return Err(InferenceError::Unavailable(
                    "speech prompt hint invalid".to_owned(),
                ));
            };
            // SAFETY: pointers are valid for the call; the returned
            // string is owned by us and freed through the facade's own
            // free function.
            unsafe {
                (with_prompt)(
                    c_model.as_ptr(),
                    c_wav.as_ptr(),
                    threads.max(1),
                    c_prompt.as_ptr(),
                )
            }
        }
        _ => {
            // SAFETY: pointers are valid for the call; the returned
            // string is owned by us and freed through the facade's own
            // free function.
            unsafe { (facade.transcribe)(c_model.as_ptr(), c_wav.as_ptr(), threads.max(1)) }
        }
    };
    if raw.is_null() {
        return Err(InferenceError::Unavailable(
            "speech transcription failed (model load or decode)".to_owned(),
        ));
    }
    let text = unsafe { std::ffi::CStr::from_ptr(raw) }
        .to_str()
        .map(ToOwned::to_owned)
        .unwrap_or_default();
    unsafe { (facade.free)(raw) };
    if text.trim().is_empty() {
        return Err(InferenceError::Unavailable(
            "no speech detected in audio".to_owned(),
        ));
    }
    Ok(text)
}

// The observer the facade's C callbacks route to on this thread. C
// function pointers cannot capture state, so the chunked entry point
// publishes the observer here for the duration of one call (the guard
// below clears it on the way out — including on unwind).
thread_local! {
    static CHUNK_OBSERVER: std::cell::Cell<Option<
        *mut (dyn essencia_inference::PipelineObserver + 'static),
    >> = const { std::cell::Cell::new(None) };
}

// Publishes the observer for one facade call and clears it on the way out
// (normal return or unwind), so a stale pointer can never leak into a
// later call.
struct ChunkObserverGuard;

impl ChunkObserverGuard {
    fn new(observer: &mut dyn essencia_inference::PipelineObserver) -> Self {
        let ptr: *mut (dyn essencia_inference::PipelineObserver + '_) =
            std::ptr::from_mut(observer);
        // SAFETY: the slot is cleared by this guard's Drop while the
        // observer is still borrowed by the caller, so the pointer is
        // never dereferenced after the borrow ends; the transmute only
        // drops the lifetime bound on the fat pointer.
        let ptr: *mut (dyn essencia_inference::PipelineObserver + 'static) =
            unsafe { std::mem::transmute(ptr) };
        CHUNK_OBSERVER.with(|cell| cell.set(Some(ptr)));
        Self
    }
}

impl Drop for ChunkObserverGuard {
    fn drop(&mut self) {
        CHUNK_OBSERVER.with(|cell| cell.set(None));
    }
}

/// SAFETY contract: runs only on the thread that owns [`CHUNK_OBSERVER`],
/// for the duration of one `essencia_whisper_transcribe_chunked` call.
unsafe extern "C" fn chunk_cancel_trampoline(_user_data: *mut libc::c_void) -> bool {
    CHUNK_OBSERVER.with(|cell| match cell.get() {
        None => false,
        Some(observer) => {
            // SAFETY: the guard published this pointer for exactly this call.
            unsafe { (*observer).is_cancelled() }
        }
    })
}

/// SAFETY contract: same as [`chunk_cancel_trampoline`].
unsafe extern "C" fn chunk_progress_trampoline(
    _user_data: *mut libc::c_void,
    completed: u64,
    total: u64,
) {
    CHUNK_OBSERVER.with(|cell| {
        if let Some(observer) = cell.get() {
            // SAFETY: the guard published this pointer for exactly this call.
            unsafe { (*observer).on_progress("transcribe", completed, total) };
        }
    });
}

/// Meeting Mode (ADR-0111 Phase 1) transcription: windowed decode with
/// cooperative cancel and per-window progress through `observer` — but only
/// for recordings over [`MEETING_LONG_AUDIO_THRESHOLD_MS`]; short memos keep
/// the proven whole-file legacy entry. Older facades (no chunked symbol) also
/// fall back to the legacy entry (no windowed cancel/progress — Stop lands at
/// the write guard instead). An observer-reported cancel surfaces as
/// [`InferenceError::Cancelled`], never as a generic failure.
pub(crate) fn whisper_facade_transcribe_chunked(
    model_path: &str,
    wav_path: &str,
    threads: u32,
    initial_prompt: Option<&str>,
    observer: &mut dyn essencia_inference::PipelineObserver,
) -> Result<String, essencia_inference::InferenceError> {
    use essencia_inference::InferenceError;
    // Short recordings: one legacy decode beats windowing + seam stitching.
    let long = match essencia_inference::wav::inspect_wav_duration_ms(wav_path) {
        Ok(duration_ms) => duration_ms > essencia_inference::MEETING_LONG_AUDIO_THRESHOLD_MS,
        Err(_) => false,
    };
    let facade = whisper_facade()?;
    if !long || facade.transcribe_chunked.is_none() {
        return whisper_facade_transcribe(model_path, wav_path, threads, initial_prompt);
    }
    let chunked = facade
        .transcribe_chunked
        .ok_or_else(|| InferenceError::Unavailable("speech facade unavailable".to_owned()))?;
    let c_model = std::ffi::CString::new(model_path)
        .map_err(|_| InferenceError::Unavailable("speech model path invalid".to_owned()))?;
    let c_wav = std::ffi::CString::new(wav_path)
        .map_err(|_| InferenceError::Io("audio path invalid".to_owned()))?;
    let c_prompt =
        match initial_prompt {
            Some(prompt) => Some(std::ffi::CString::new(prompt).map_err(|_| {
                InferenceError::Unavailable("speech prompt hint invalid".to_owned())
            })?),
            None => None,
        };
    let guard = ChunkObserverGuard::new(observer);
    // SAFETY: pointers are valid for the call; the returned string is owned
    // by us and freed through the facade's own free function. The trampolines
    // reach the observer only through the thread-local the guard publishes.
    let raw = unsafe {
        chunked(
            c_model.as_ptr(),
            c_wav.as_ptr(),
            threads.max(1),
            c_prompt
                .as_ref()
                .map_or(std::ptr::null(), |prompt| prompt.as_ptr()),
            Some(chunk_cancel_trampoline),
            Some(chunk_progress_trampoline),
            std::ptr::null_mut(),
        )
    };
    drop(guard);
    if raw.is_null() {
        // The facade returns null for both failure and cancellation; the
        // observer's own cancel state tells them apart honestly.
        if observer.is_cancelled() {
            return Err(InferenceError::Cancelled(
                "transcription cancelled".to_owned(),
            ));
        }
        return Err(InferenceError::Unavailable(
            "speech transcription failed (model load or decode)".to_owned(),
        ));
    }
    let text = unsafe { std::ffi::CStr::from_ptr(raw) }
        .to_str()
        .map(ToOwned::to_owned)
        .unwrap_or_default();
    unsafe { (facade.free)(raw) };
    if text.trim().is_empty() {
        return Err(InferenceError::Unavailable(
            "no speech detected in audio".to_owned(),
        ));
    }
    Ok(text)
}

/// Additive timed chunked transcription via the facade (ADR-0112 Slice 2).
/// Returns `Err(Unavailable)` when an older `.so` lacks the symbol so callers
/// fail open cleanly to standard untimed transcription.
pub(crate) fn whisper_facade_transcribe_chunked_timed(
    model_path: &str,
    wav_path: &str,
    threads: u32,
    initial_prompt: Option<&str>,
    observer: &mut dyn essencia_inference::PipelineObserver,
) -> Result<
    Vec<essencia_core::diarization::TimedTranscriptSegment>,
    essencia_inference::InferenceError,
> {
    use essencia_inference::InferenceError;
    let facade = whisper_facade()?;
    let chunked_timed = facade.transcribe_chunked_timed.ok_or_else(|| {
        InferenceError::Unavailable("timed transcription symbol unavailable".to_owned())
    })?;
    let c_model = std::ffi::CString::new(model_path)
        .map_err(|_| InferenceError::Unavailable("speech model path invalid".to_owned()))?;
    let c_wav = std::ffi::CString::new(wav_path)
        .map_err(|_| InferenceError::Io("audio path invalid".to_owned()))?;
    let c_prompt =
        match initial_prompt {
            Some(prompt) => Some(std::ffi::CString::new(prompt).map_err(|_| {
                InferenceError::Unavailable("speech prompt hint invalid".to_owned())
            })?),
            None => None,
        };
    let guard = ChunkObserverGuard::new(observer);
    let raw = unsafe {
        chunked_timed(
            c_model.as_ptr(),
            c_wav.as_ptr(),
            threads.max(1),
            c_prompt
                .as_ref()
                .map_or(std::ptr::null(), |prompt| prompt.as_ptr()),
            Some(chunk_cancel_trampoline),
            Some(chunk_progress_trampoline),
            std::ptr::null_mut(),
        )
    };
    drop(guard);
    if raw.is_null() {
        if observer.is_cancelled() {
            return Err(InferenceError::Cancelled(
                "transcription cancelled".to_owned(),
            ));
        }
        return Err(InferenceError::Unavailable(
            "timed speech transcription failed".to_owned(),
        ));
    }
    let json = unsafe { std::ffi::CStr::from_ptr(raw) }
        .to_str()
        .map(ToOwned::to_owned)
        .unwrap_or_default();
    unsafe { (facade.free)(raw) };
    let segments: Vec<essencia_core::diarization::TimedTranscriptSegment> =
        serde_json::from_str(&json).map_err(|err| {
            InferenceError::Parse(format!("invalid timed transcript JSON: {err}"))
        })?;
    Ok(segments)
}

/// Best-effort speech-model warm via the facade (ADR-0011): false when
/// the facade is unavailable or predates the warm symbols.
pub(crate) fn whisper_facade_warm(model_path: &str) -> bool {
    let Ok(facade) = whisper_facade() else {
        return false;
    };
    let Some(warm) = facade.warm else {
        return false;
    };
    let Ok(c_model) = std::ffi::CString::new(model_path) else {
        return false;
    };
    // SAFETY: pointer valid for the call; facade copies what it needs.
    unsafe { warm(c_model.as_ptr()) == 1 }
}

/// Best-effort speech-model unload via the facade (ADR-0011).
pub(crate) fn whisper_facade_unload() {
    if let Some(unload) = whisper_facade().ok().and_then(|facade| facade.unload) {
        // SAFETY: plain C function, no arguments.
        unsafe { unload() };
    }
}
