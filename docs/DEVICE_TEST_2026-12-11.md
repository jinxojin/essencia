# On-device test session — 2026-12-11 (~10:52–11:05)

Device: `A059` / `AsteroidsEEA` (SM7635, arm64-v8a), Android 17 (SDK 37),
battery 90% on USB. CPU gate inputs present (`asimddp`, `fphp`, `asimdhp`).
Build: local debug APK at HEAD `d960cb8` (sha256
`eff3b37457be93f12941f2f96201cc9ae219cde5a1d823dbf81096dea318ccb8`).
Screenshots/dumps: `/tmp/opencode/device-test/` (01–15; 16 empty — taken
after unplug).

## Results

- **Install:** existing package was CI-signed → `INSTALL_FAILED_UPDATE_INCOMPATIBLE`;
  clean uninstall/reinstall (fresh identity `f33175bd9fb08342`). Cold launch
  1468 ms, relaunch after force-stop 892 ms.
- **Text capture + persistence ✅:** note composed, captured, survived
  force-stop/relaunch. Deterministic-fallback Process ✅:
  `Processed (text, fallback, 1 task(s) created)`, title rewritten to
  "Call the dentist", `AI FALLBACK` chip persisted.
- **Voice recorder ✅:** permission dialog approved, 27 s recording saved as
  `files/audio/voice-1796986493947.wav` (868 KB, 16 kHz mono PCM16 ✓).
  Host-played JFK clip partially audible (energy spike seconds 15–17) —
  usable for the pending whisper transcription test.
- **Settings/Models screens ✅** render with live state.
- **Lite pack in-app download over 5G ✅** (one file per "Download missing"
  tap; `.part` → rename; all SHA-256 verified **on-device** against catalog):
  text `bd258782…c517` (~10:59), mmproj `56e4c6…2453` (11:00),
  whisper-base `422f1ae4…8898` (11:02).
- **Engine check (calibration) ✅** completed <15 s: `cpu · 4 thread(s) ·
  prefill 145 tok/s · decode 19 tok/s · first token 311 ms`. Battery temp
  steady 30.0 °C. Result persisted by the app.

## Bugs found

Status 2026-12-11 later: all three fixed in code (two-row card footer with
truncating HLC, WAL-inclusive storage size, current Models copy); Gradle
`assembleDebug`/`lintDebug`/`testDebugUnitTest` green. **On-device
re-verification pending** — phone was unplugged at session end; fixed APK
sha256 `86e4c2b390cdd3b64de1db0c903cb298acf0329e48a8603c6d0fa27bd7ac5630`
installs as an in-place update (same local debug signature).

Second pass (`essencia-mobile-ui` skill §6 findings, same day): Process
busy state, edge-to-edge IME/system-bar insets at the root scaffold, notes
list owns remaining height, Trash action spacing. Build/lint/unit/greps
green; APK sha256 `f10c204caf35ad83389b9aee92f077364da7299ccbbda76ac900c41591b8a798`.
On-device re-verification still pending reconnect — especially keyboard
behavior under edge-to-edge, and the since-installed Lite model's first
real Process run (text note, then the JFK-attempt voice memo).

1. **P1 — note-card action row overflow.** ✅ fixed (see status above) In `home/HomeScreen.kt` (~line 311)
   the HLC `Text` has no `maxLines`/weight, so it consumes intrinsic width in
   the action `Row`: the Trash button is squeezed to ~126 px and wraps
   letter-by-letter vertically (352 px tall). After processing adds the
   `AI FALLBACK` chip, Process + Trash are pushed off the card's right edge
   (same on voice cards). Fix: HLC text `maxLines = 1` + ellipsis with
   `Modifier.weight(1f, fill = false)`, drop the `Spacer(weight(1f))`, keep
   buttons at intrinsic width (or move actions to their own row).
2. **Minor — Storage line** reports `Database 4 KB` (the `.db` file only;
   ~1.2 MB sits in the WAL). Cosmetic; count db+wal+shm or checkpoint size.
3. **Minor — stale copy:** Models intro still says the engine "lands in the
   next slice" (slices 3–5 have shipped). Update copy.

## Not yet exercised (session cut short by unplug at 11:05)

- Process text note with the real LLM (4-thread calibration now persisted)
- Process voice memo → whisper-base transcription of the JFK-attempt WAV
- Image capture → Process (vision); image-entry path on phone TBD
- QR pairing + LAN sync vs desktop (desktop peer-sync has since landed:
  `cae3ca0`); Trash/restore/purge UI flow; share-sheet `ACTION_SEND`;
  Quick Settings tile; Vulkan A/B (no GPU backend compiled yet)

## Device state left behind

- `svc power stayon usb` set during the session (setting = 2). Revert with
  `adb shell svc power stayon false` when reconnected.
- App data on phone: 1 text note (fallback-processed), 1 voice memo,
  Lite pack installed (~761 MB in `files/models`).
- `RECORD_AUDIO` granted to the app.
