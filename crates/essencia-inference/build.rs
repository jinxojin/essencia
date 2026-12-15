//! OpenCL spike (2026-12-15): llama-cpp-sys-2 compiles ggml-opencl
//! but leaves the final `-lOpenCL` link to the top-level crate.
//! When OPENCL_LIBRARY points at an aarch64 libOpenCL.so (the NDK
//! ships none), add its directory to the link search path and link
//! it. Android-only: host builds keep undefined cl* symbols in the
//! rlib (check/clippy never link a final binary through here), and
//! desktop never enables the vulkan/opencl features.

use std::path::Path;

fn main() {
    println!("cargo:rerun-if-env-changed=OPENCL_LIBRARY");
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if target_os != "android" {
        return;
    }
    if let Ok(library) = std::env::var("OPENCL_LIBRARY") {
        if let Some(dir) = Path::new(&library).parent() {
            println!("cargo:rustc-link-search=native={}", dir.display());
        }
        println!("cargo:rustc-link-lib=OpenCL");
    }
}
