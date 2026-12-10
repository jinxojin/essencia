//! Standalone UniFFI bindings generator for the bridge library.
//!
//! ```sh
//! cargo run -p essencia-mobile-ffi --bin uniffi-bindgen -- generate \
//!     --library target/debug/libessencia_mobile.so \
//!     --language kotlin --out-dir android/app/src/main/java
//! ```

fn main() {
    uniffi::uniffi_bindgen_main()
}
