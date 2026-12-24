## Summary

<!-- What changed and why? Keep the description concise. -->

## Verification

- [ ] `scripts/release-gate.sh --host`
- [ ] `python3 scripts/check-ste100-docs.py`
- [ ] Android build and unit tests pass (`cd android && ./gradlew assembleDebug lintDebug testDebugUnitTest`)
- [ ] Tested on a physical device (`dev.essencia.mobile.debug` / **Essencia Dev**) when UI, gestures, audio, camera, or sync changed. Note the device and Android version.

## Cross-Repo Parity (`essencia-desktop`)

- [ ] Does not affect shared contracts (`essencia-core`, migrations `0001..0009`, sync protocol, prompts, design tokens)
- [ ] Shared contract changed — corresponding desktop follow-up noted below:

<!-- Link or note desktop follow-up if applicable -->
