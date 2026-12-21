//! Vision generation (ADR-0008 slice 5): the mtmd projector path and
//! the bilinear RGB downscaler that keeps every image inside the
//! fixed pixel budget before encoding.

use std::num::NonZeroU32;
use std::path::Path;

use llama_cpp_2::context::params::LlamaContextParams;
use llama_cpp_2::llama_batch::LlamaBatch;
use llama_cpp_2::model::params::LlamaModelParams;
use llama_cpp_2::mtmd::{MtmdBitmap, MtmdInputText};

use crate::extraction::InferenceError;

use super::cache::{cached_model, model_cache_key, restore_mtmd, take_or_load_mtmd};
use super::{
    DecodeOptions, JsonObjectTracker, LlamaConfig, backend, build_sampler, check_decode_deadline,
    rejected, unavailable,
};

/// Image token budget guard (mobile CPU ViT tuning): cap total pixels at
/// 896² so worst-case ViT compute and memory stay fixed, and allow a
/// 1344 px long side so tall 20:9 phone screenshots scale by the pixel
/// cap (~599×1339 for a 1080×2412 capture) instead of being crushed to
/// 401×896 by the old side cap — nearly 1.5× sharper text within the
/// exact same pixel budget.
pub const MAX_IMAGE_SIDE: u32 = 1344;
pub const MAX_IMAGE_PIXELS: u64 = 896 * 896;

/// Bilinear downscale of packed RGB24 pixels to fit the vision budget.
/// Pure; unit-tested. Pixel-center sampling averages neighboring samples
/// so 1-2 px UI text stays legible where nearest-neighbor aliasing drops
/// it to a single hard sample.
pub fn downscale_rgb_limit(
    nx: u32,
    ny: u32,
    rgb: &[u8],
    max_side: u32,
    max_pixels: u64,
) -> (u32, u32, Vec<u8>) {
    let pixels = u64::from(nx) * u64::from(ny);
    if nx == 0 || ny == 0 || rgb.len() < (pixels as usize) * 3 {
        return (nx, ny, rgb.to_vec());
    }
    if nx.max(ny) <= max_side && pixels <= max_pixels {
        return (nx, ny, rgb.to_vec());
    }
    let scale_side = f64::from(max_side) / f64::from(nx.max(ny));
    let scale_pixels = (max_pixels as f64 / pixels as f64).sqrt();
    let scale = scale_side.min(scale_pixels).min(1.0);
    let new_nx = ((f64::from(nx) * scale) as u32).max(1);
    let new_ny = ((f64::from(ny) * scale) as u32).max(1);
    let mut out = vec![0u8; (new_nx * new_ny * 3) as usize];
    let max_x = nx as usize - 1;
    let max_y = ny as usize - 1;
    for y in 0..new_ny {
        let src_y = ((f64::from(y) + 0.5) * f64::from(ny) / f64::from(new_ny) - 0.5)
            .clamp(0.0, max_y as f64);
        let y0 = src_y.floor() as usize;
        let y1 = (y0 + 1).min(max_y);
        let fy = (src_y - y0 as f64) as f32;
        let wy0 = 1.0 - fy;
        for x in 0..new_nx {
            let src_x = ((f64::from(x) + 0.5) * f64::from(nx) / f64::from(new_nx) - 0.5)
                .clamp(0.0, max_x as f64);
            let x0 = src_x.floor() as usize;
            let x1 = (x0 + 1).min(max_x);
            let fx = (src_x - x0 as f64) as f32;
            let wx0 = 1.0 - fx;
            let top = (y0 * nx as usize + x0) * 3;
            let top_right = (y0 * nx as usize + x1) * 3;
            let bottom = (y1 * nx as usize + x0) * 3;
            let bottom_right = (y1 * nx as usize + x1) * 3;
            let dst = (y as usize * new_nx as usize + x as usize) * 3;
            for channel in 0..3usize {
                let row_top =
                    rgb[top + channel] as f32 * wx0 + rgb[top_right + channel] as f32 * fx;
                let row_bottom =
                    rgb[bottom + channel] as f32 * wx0 + rgb[bottom_right + channel] as f32 * fx;
                out[dst + channel] = (row_top * wy0 + row_bottom * fy).round() as u8;
            }
        }
    }
    (new_nx, new_ny, out)
}

/// Generates completion text for a prompt containing the
/// `<__media__>` placeholder, with `image_path` encoded through the
/// mmproj projector at `mmproj_path` (ADR-0008 slice 5). Failures in
/// the vision-specific stages (projector load, image decode,
/// tokenize, eval) map to `Rejected` so the pipeline's ladder can
/// degrade to its text-only attempt; text-model load failures stay
/// `Unavailable`.
pub fn generate_with_image(
    model_path: &str,
    mmproj_path: &str,
    image_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
) -> Result<String, InferenceError> {
    generate_with_image_with_schema(
        model_path,
        mmproj_path,
        image_path,
        prompt,
        config,
        temperature,
        None,
    )
}

/// Vision generation with optional JSON-schema grammar enforcement
/// (Stage 1 Vision Gate strict structured output).
pub fn generate_with_image_with_schema(
    model_path: &str,
    mmproj_path: &str,
    image_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    schema: Option<&str>,
) -> Result<String, InferenceError> {
    generate_with_image_with_options(
        model_path,
        mmproj_path,
        image_path,
        prompt,
        config,
        temperature,
        DecodeOptions {
            schema,
            stop_on_json_close: false,
            deadline: None,
        },
    )
}

/// Vision generation with full [`DecodeOptions`] (cached `MtmdContext`,
/// retry grammar, root JSON early-stop, and wall-clock deadline).
pub fn generate_with_image_with_options(
    model_path: &str,
    mmproj_path: &str,
    image_path: &str,
    prompt: &str,
    config: &LlamaConfig,
    temperature: f32,
    options: DecodeOptions<'_>,
) -> Result<String, InferenceError> {
    if !Path::new(model_path).is_file() {
        return Err(unavailable(format!(
            "text model file not found: {model_path}"
        )));
    }
    if !Path::new(mmproj_path).is_file() {
        return Err(rejected(format!(
            "vision projector file not found: {mmproj_path}"
        )));
    }
    if !Path::new(image_path).is_file() {
        return Err(rejected(format!("image file not found: {image_path}")));
    }
    let backend = backend()?;

    let mut model_params = LlamaModelParams::default();
    if config.gpu_layers > 0 {
        model_params =
            model_params.with_n_gpu_layers(u32::try_from(config.gpu_layers).unwrap_or(u32::MAX));
    }
    let model_key = model_cache_key(model_path, config.gpu_layers);
    let model = cached_model(backend, model_path, &model_params, config.gpu_layers)?;
    let vocab = model.vocab();

    let (decode, batch) = config.effective_threads();
    let ctx_params = LlamaContextParams::default()
        .with_n_ctx(NonZeroU32::new(config.n_ctx.max(64)))
        .with_n_threads(decode)
        .with_n_threads_batch(batch);
    let mut ctx = model
        .new_context(backend, ctx_params)
        .map_err(|err| unavailable(format!("llama.cpp context failed: {err}")))?;

    // ViT patch encoding is prefill-shaped work: keep it on the full
    // batch thread count even when decode is calibrated lower.
    let (mtmd_key, mut mtmd_ctx) =
        take_or_load_mtmd(&model_key, &model, mmproj_path, config.gpu_layers, batch)?;
    if !mtmd_ctx.support_vision() {
        return Err(rejected(
            "this projector/model does not support vision input".to_owned(),
        ));
    }

    let result = (|| -> Result<String, InferenceError> {
        let bitmap = MtmdBitmap::from_file(&mtmd_ctx, image_path, false)
            .map_err(|err| rejected(format!("image could not be decoded: {err}")))?;
        // Apply the pixel budget before encoding (see downscale docs).
        let bitmap_owned;
        let bitmap = if bitmap.nx().max(bitmap.ny()) > MAX_IMAGE_SIDE
            || u64::from(bitmap.nx()) * u64::from(bitmap.ny()) > MAX_IMAGE_PIXELS
        {
            let (nx, ny, rgb) = downscale_rgb_limit(
                bitmap.nx(),
                bitmap.ny(),
                bitmap.data(),
                MAX_IMAGE_SIDE,
                MAX_IMAGE_PIXELS,
            );
            bitmap_owned = MtmdBitmap::from_image_data(nx, ny, &rgb)
                .map_err(|err| rejected(format!("image resize failed: {err}")))?;
            &bitmap_owned
        } else {
            &bitmap
        };

        let chunks = mtmd_ctx
            .tokenize(
                MtmdInputText {
                    text: prompt.to_owned(),
                    add_special: false,
                    parse_special: true,
                },
                &[bitmap],
            )
            .map_err(|err| rejected(format!("vision tokenize failed: {err}")))?;
        let prompt_tokens = chunks.total_tokens();
        let budget = (config.n_ctx as usize).saturating_sub(prompt_tokens);
        if budget == 0 {
            return Err(rejected(format!(
                "prompt + image ({prompt_tokens} tokens) does not fit the {}-token context",
                config.n_ctx
            )));
        }
        let max_new = (config.max_tokens as usize).min(budget);

        let n_batch = i32::try_from(ctx.n_batch()).unwrap_or(512);
        let n_past = chunks
            .eval_chunks(&mut mtmd_ctx, &mut ctx, 0, 0, n_batch, true)
            .map_err(|err| rejected(format!("vision encode/prefill failed: {err}")))?;

        let mut sampler = build_sampler(&model, temperature, options.schema)?;
        let mut json_tracker = options.stop_on_json_close.then(JsonObjectTracker::new);
        let mut piece_buf = Vec::with_capacity(16);
        let mut output: Vec<llama_cpp_2::token::LlamaToken> = Vec::new();
        // Reused batch + no forward pass after the final token (ctx is
        // dropped right after the loop) — same cleanup as the text path.
        let mut next = LlamaBatch::new(1, 1);
        for step in 0..max_new {
            check_decode_deadline(options.deadline)?;
            // `LlamaSampler::sample` calls `llama_sampler_accept` internally; calling
            // `sampler.accept(token)` again double-feeds grammar samplers and aborts
            // with `GGML_ASSERT(!stacks.empty())`.
            let token = sampler.sample(&ctx, -1);
            if vocab.is_eog(token) {
                break;
            }
            output.push(token);
            if let Some(tracker) = json_tracker.as_mut() {
                piece_buf.clear();
                vocab.token_to_piece_into(token, &mut piece_buf, false, None);
                if tracker.push_bytes(&piece_buf) {
                    break;
                }
            }
            if step + 1 >= max_new {
                break;
            }
            let pos = n_past + i32::try_from(output.len() - 1).unwrap_or(i32::MAX);
            next.clear();
            next.add(token, pos, &[0], true)
                .map_err(|err| rejected(format!("llama.cpp batch failed: {err}")))?;
            ctx.decode(&mut next)
                .map_err(|err| rejected(format!("llama.cpp decode failed: {err}")))?;
        }
        let bytes = vocab.detokenize(&output, true, false);
        Ok(String::from_utf8_lossy(&bytes).into_owned())
    })();

    // Reuse the loaded projector across captures; drop on fatal decode error so
    // a poisoned state never carries over.
    if result.is_ok() {
        restore_mtmd(&model_key, mtmd_key, mtmd_ctx);
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn downscale_noop_within_budget() {
        let data = vec![7u8; 4 * 3 * 3];
        let (nx, ny, out) = downscale_rgb_limit(4, 3, &data, 1280, 1280 * 1280);
        assert_eq!((nx, ny), (4, 3));
        assert_eq!(out, data);
    }

    #[test]
    fn downscale_caps_long_side() {
        let (nx, ny) = (2560, 1440);
        let data = vec![128u8; (nx * ny * 3) as usize];
        let (out_x, out_y, out) = downscale_rgb_limit(nx, ny, &data, 1280, u64::MAX);
        assert_eq!(out_x, 1280);
        assert_eq!(out_y, 720);
        assert_eq!(out.len(), (out_x * out_y * 3) as usize);
    }

    #[test]
    fn downscale_caps_total_pixels() {
        // Square image over the pixel cap but under the side cap is
        // impossible (side cap squared == pixel cap); use a custom
        // smaller pixel budget to exercise that branch.
        let data = vec![9u8; 100 * 100 * 3];
        let (nx, ny, _) = downscale_rgb_limit(100, 100, &data, 10_000, 2500);
        assert_eq!(nx * ny, 2500);
    }

    #[test]
    fn downscale_averages_pixels_bilinearly() {
        // 2x1: red, green -> 1x1 averages to half-intensity red+green.
        let data = vec![255, 0, 0, 0, 255, 0];
        let (nx, ny, out) = downscale_rgb_limit(2, 1, &data, 1, u64::MAX);
        assert_eq!((nx, ny), (1, 1));
        assert_eq!(out, vec![128, 128, 0]);
    }

    #[test]
    fn downscale_checkerboard_averages_not_aliases() {
        // 8x8 single-pixel checkerboard -> 4x4 bilinear: every output
        // pixel straddles a black/white border and averages to mid-gray
        // 128. Nearest-neighbor aliasing would emit pure 0/255 blocks.
        let (nx, ny) = (8u32, 8u32);
        let mut data = Vec::with_capacity((nx * ny * 3) as usize);
        for y in 0..ny {
            for x in 0..nx {
                let level = if (x + y) % 2 == 0 { 255 } else { 0 };
                data.extend_from_slice(&[level, level, level]);
            }
        }
        let (out_x, out_y, out) = downscale_rgb_limit(nx, ny, &data, 4, u64::MAX);
        assert_eq!((out_x, out_y), (4, 4));
        assert_eq!(out.len(), (out_x * out_y * 3) as usize);
        for pixel in out.as_chunks::<3>().0 {
            assert_eq!(
                *pixel,
                [128, 128, 128],
                "checkerboard must average to mid-gray"
            );
        }
    }

    #[test]
    fn downscale_stripe_produces_smooth_intermediates() {
        // 20x1 alternating 1px stripes -> 8x1 bilinear: sample positions
        // land at quarter/three-quarter weights, so the output carries
        // smooth intermediates (64/191), never hard 0/255 drops.
        let (nx, ny) = (20u32, 1u32);
        let mut data = Vec::with_capacity((nx * ny * 3) as usize);
        for x in 0..nx {
            let level = if x % 2 == 0 { 255 } else { 0 };
            data.extend_from_slice(&[level, level, level]);
        }
        let (out_x, out_y, out) = downscale_rgb_limit(nx, ny, &data, 8, u64::MAX);
        assert_eq!((out_x, out_y), (8, 1));
        let levels: Vec<u8> = out.as_chunks::<3>().0.iter().map(|px| px[0]).collect();
        assert_eq!(levels, vec![64, 64, 191, 191, 64, 64, 191, 191]);
        for level in &levels {
            assert!(
                (1..=254).contains(level),
                "expected smooth intermediate, got {level}"
            );
        }
    }

    #[test]
    fn downscale_respects_max_image_side_bound() {
        // 2000x1500 through the shipped budget constants is pixel-bound
        // (the pixel cap is stricter than the 1344 side cap): both bounds
        // must hold and the pixel budget must stay fully used.
        let (nx, ny) = (2000u32, 1500u32);
        let data = vec![90u8; (nx * ny * 3) as usize];
        let (out_x, out_y, out) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        assert!(out_x <= MAX_IMAGE_SIDE);
        assert!(out_y <= MAX_IMAGE_SIDE);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
        assert!(u64::from(out_x) * u64::from(out_y) >= MAX_IMAGE_PIXELS * 99 / 100);
        assert_eq!(out.len(), (out_x * out_y * 3) as usize);
        // A wide-but-thin image (700k px, under the pixel cap) is
        // side-bound instead: the long side lands exactly on MAX_IMAGE_SIDE.
        let (nx, ny) = (1400u32, 500u32);
        let data = vec![90u8; (nx * ny * 3) as usize];
        let (out_x, out_y, _) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        assert_eq!(out_x, MAX_IMAGE_SIDE);
        assert_eq!(out_y, 480);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
    }

    #[test]
    fn downscale_tall_phone_screenshot_keeps_pixel_budget() {
        // 1080x2412 (20:9 Android screenshot): the pixel cap binds, not
        // the side cap — width must no longer be crushed to ~401 px by
        // MAX_IMAGE_SIDE = 896, and the budget must stay respected.
        let (nx, ny) = (1080u32, 2412u32);
        let data = vec![90u8; (nx * ny * 3) as usize];
        let (out_x, out_y, _) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        assert!(out_x >= 580, "width crushed: {out_x}");
        assert!(out_y <= MAX_IMAGE_SIDE);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
        assert!(
            u64::from(out_x) * u64::from(out_y) >= MAX_IMAGE_PIXELS * 99 / 100,
            "pixel budget underused: {}",
            u64::from(out_x) * u64::from(out_y)
        );
    }

    #[test]
    fn image_budget_caps_pixels_and_1344_long_side() {
        assert_eq!(MAX_IMAGE_SIDE, 1344);
        assert_eq!(MAX_IMAGE_PIXELS, 896 * 896);
        let (nx, ny) = (1920, 1080);
        let data = vec![0u8; (nx * ny * 3) as usize];
        let (out_x, out_y, _) =
            downscale_rgb_limit(nx, ny, &data, MAX_IMAGE_SIDE, MAX_IMAGE_PIXELS);
        // Pixel-bound: under the 1344 side cap, budget fully used.
        assert!(out_x < MAX_IMAGE_SIDE);
        assert!(out_y < MAX_IMAGE_SIDE);
        assert!(u64::from(out_x) * u64::from(out_y) <= MAX_IMAGE_PIXELS);
        assert!(u64::from(out_x) * u64::from(out_y) >= MAX_IMAGE_PIXELS * 99 / 100);
    }
}
