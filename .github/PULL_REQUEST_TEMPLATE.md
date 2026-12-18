## Summary

<!-- What changed and why? Keep the description concise. -->

## Verification

- [ ] `cargo fmt --check`
- [ ] `cargo clippy --workspace --all-targets -- -D warnings`
- [ ] `cargo test --workspace`
- [ ] `cargo test -p essencia-inference --features native-llama` (if touching inference/prompts)
- [ ] `cd android && ./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:verifyPaparazziDebug`
- [ ] Tested on a physical device (`dev.essencia.mobile.debug` / **Essencia Dev**) — note device/Android version if UI, gestures, audio, camera, or sync changed

## Cross-Repo Parity (`open-essential`)

- [ ] Does not affect shared contracts (`essencia-core`, migrations `0001..0007`, sync protocol, prompts, design tokens)
- [ ] Shared contract changed — corresponding desktop follow-up noted below:

<!-- Link or note desktop follow-up if applicable -->
