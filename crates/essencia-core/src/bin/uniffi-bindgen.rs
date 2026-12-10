//! Standalone UniFFI bindings generator.
//!
//! Run from `crates/essencia-core` (or via the Android Gradle `bindgen` task):
//!
//! ```sh
//! cargo run --bin uniffi-bindgen -- generate \
//!     --library target/debug/libessencia_core.so \
//!     --language kotlin --out-dir ../../android/app/src/main/java
//! ```
//!
//! `cargo-ndk` produces `libessencia_core.so` per ABI; the same command then
//! emits the Kotlin bindings from the compiled library's embedded UDL.

fn main() {
    uniffi::uniffi_bindgen_main()
}
