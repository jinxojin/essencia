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
type WhisperFreeFn = unsafe extern "C" fn(*mut libc::c_char);
type WhisperWarmFn = unsafe extern "C" fn(*const libc::c_char) -> i32;
type WhisperUnloadFn = unsafe extern "C" fn();

struct WhisperFacade {
    transcribe: WhisperTranscribeFn,
    // Optional (additive vision-first symbol): absent in older facades,
    // in which case transcription falls back to the legacy 3-arg entry.
    transcribe_with_prompt: Option<WhisperTranscribeWithPromptFn>,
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
        Some(WhisperFacade {
            transcribe: std::mem::transmute::<*mut libc::c_void, WhisperTranscribeFn>(
                transcribe_ptr,
            ),
            transcribe_with_prompt,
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
