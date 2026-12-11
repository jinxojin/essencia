# ADR-0009: Host-rendered screenshot tests (Paparazzi) for agent-verifiable UI

- **Status:** Accepted (2026-12-11, maintainer-requested spike)
- **License check:** Paparazzi is Apache-2.0 — compatible with GPL-3.0-or-later
  (same class as the MIT/Apache crates already in use; no MPL/proprietary terms).

## Context

UI quality bugs (e.g. the note-card row overflow found 2026-12-11) were only
visible on a physical phone. The agent cannot drive the Android Studio GUI,
and this workstation has no emulator package, system images, or `/dev/kvm`
(and no passwordless sudo to enable it), so emulator screenshots are not
available on demand. We need a way to *see* Compose screens from the agent
side, in-session, without hardware.

## Decision

Adopt **Paparazzi** (`app.cash.paparazzi`, 2.0.0-alpha05 — the line built
against AGP 8.13.2 / Java 21, supporting pre-AGP-9 consumers) for
host-rendered screenshot tests:

- `@Preview`-style snapshot tests render real composables (with real
  `EssenciaTheme` tokens) on the JVM via layoutlib and compare against
  committed golden PNGs under `android/app/src/test/snapshots/images/`
  (Paparazzi 2.0's default snapshot directory).
- Record: `./gradlew :app:recordPaparazziDebug`; verify:
  `./gradlew :app:verifyPaparazziDebug` (part of the validation gate).
- Screens must expose stateless, previewable components to be covered
  (starting with the extracted `home/NoteCard.kt`); stateful scaffolds stay
  device-verified. This also nudges the codebase toward reusable primitives,
  per `docs/COMPONENTS.md`.

## Alternatives rejected

- **Android Studio GUI/previews by hand:** not agent-drivable; also not
  installed on this workstation.
- **Headless emulator:** needs emulator + x86_64 system image downloads and
  `/dev/kvm` (sudo-gated here); software rendering without KVM is too slow
  for an iterate loop. Revisit if a KVM-capable CI runner appears — device
  screenshots remain the ground truth for keyboard/insets behavior.
- **Roborazzi/Robolectric:** heavier (full framework shadows + native
  graphics), slower, more version surface for the same golden-PNG outcome.

## Consequences / limitations

- Goldens render with layoutlib fonts, not the phone's rasterizer: judge
  layout/hierarchy/truncation from goldens, judge final feel on device.
- Golden updates are deliberate: re-record, eyeball the PNG diff, commit.
- Paparazzi is pre-1.0 (2.0 alphas): pin the exact version; upgrade
  intentionally (AGP 9 migration will require re-recording).
