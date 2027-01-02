# ADR index — Essencia Mobile

Every accepted decision in `docs/decisions/`, oldest first. The
**Status** column is extracted from each ADR's own `Status:` line
where present; ADRs without one predate the convention and are
still accepted unless a later ADR says otherwise — when two ADRs
conflict, the later one wins (each amending ADR names the one it
amends). ADR filenames are stable; never edit an accepted ADR to
change history — supersede it with a new one.

Reading guidance:

- `0001`–`0012` — foundation: shared core, sync, capture accessibles.
- `0013`–`0036` — desktop-IA shell, dock/search evolution, settings,
  composer origins, backup export (ADR-0036).
- `0037`–`0065` — the standalone composer saga (gesture vocabulary,
  deferred save, motion, crop, hold-to-talk); each ADR amends the
  previous, so read the latest in any chain you touch.
- `0066`–`0091` — processing/For-You/backup hardening: orbit border
  (0066), dynamic due labels + sections (0069/0070), highlights
  (0071–0074), backup import + trash retention (0075), paging
  (0076), CI/release engineering (0077), device verification (0078),
  collections UI (0079), Light bars + accessibility (0080),
  model presets (0081), combined pack box (0082), Local AI
  spacing density (0083), Capture organisation + Engine
  configuration (0084), Engine configuration advanced dropdown
  (0085), inspector parity (0086), design-sync register (0087),
  pairing text transfer (0088), clipboard capture (0089), vault merge on pairing (0090), pairing payload v2 (0091).
- `0092`–`0103` — release & shell evolution: self-update (0092), spacing
  rhythm (0093), composer yellow bar (0094), canonical radius 20 (0095),
  backup media folder (0096), homescreen widgets (0097), prompt writing
  style (0098), task reminders (0099), MPL uniffi review (0100), GPU spike
  (0101), power-button tap-to-talk (0102), native overlay composer (0103).
- `0104`–`0105` — runtime & tooling: LiteRT-LM 0.21 bundle format (0104),
  local read-only HTTP + MCP endpoint (0105).
- `0106`–`0110` — Local API, vault key, onboarding, search: opt-in mutable
  Local API scopes (0106), vault-key lifecycle (0107), first-install
  onboarding (0108), hybrid semantic search + Ask Vault (0109), and
  vault-key recovery + rotation (0110).
- `0111` — Meeting/Tape Mode Phase 1 Slice A: chunked whisper
  transcription and Map-Reduce notes (pipeline + additive C ABI +
  streaming save); the §8 fast-entry and §9 Tape Mode addenda record the
  mobile slices 1–7 follow-ups.
- `0112` — Tape Speaker Diarization, Local Voice ID, and Settings > Tape
  (shared `0010_tape_speakers.sql`, pure `essencia_core::diarization`,
  `TapeKindPreference`, and live `Settings > Tape`; Slice 1 zero new deps).
- `0113` — Tape-Aware Ask Vault & Ask This Tape (pure
  `essencia_core::tape_ask` excerpt selection + tape prompt + `[MM:SS]`
  citation parser, additive UniFFI, and the Mobile Ask Vault seek
  citations; Slice 1 = Steps 0–4 + 6, Step 5 open).
- `0114` — Voice ID and Tape Segments Bidirectional Sync (zero-migration
  `("collection", "speaker_profile:<id>")` log encoding,
  `Capture.tape_segments` in the AI dual-stamp group, convergent `is_self`
  tie-breaker, tombstone voiceprint zeroing, FK-safe out-of-order segment
  apply).

| ADR | Title | Status |
| --- | --- | --- |
| [0001](0001-shared-core-and-storage.md) | Shared Rust core, shared SQL schema, per-platform SQL engine | accepted (no status line) |
| [0002](0002-iroh-direct-transport.md) | iroh for the direct transport; blobs deferred behind a canary flag | accepted (no status line) |
| [0003](0003-p2p-first-self-hosted-mailbox.md) | P2P-first sync, user-hosted mailbox node, internet relay opt-in | accepted (no status line) |
| [0004](0004-lan-discovery-mdns.md) | LAN discovery via mDNS (`mdns-sd`), behind feature `lan-discovery` | accepted (no status line) |
| [0005](0005-capture-ai-dual-stamp-split.md) | Capture dual-stamp split — user group vs AI group | accepted (no status line) |
| [0006](0006-ffi-transport-surface.md) | FFI transport surface — Rust-owned session behind a blocking bridge | accepted (no status line) |
| [0007](0007-qr-pairing-dependencies.md) | QR pairing dependencies — ZXing core + zxing-android-embedded | accepted (no status line) |
| [0008](0008-on-device-processing.md) | On-device capture processing — model packs, custom import, manual trigger | accepted (no status line); manual-trigger superseded by `0010` |
| [0009](0009-screenshot-testing.md) | Host-rendered screenshot tests (Paparazzi) for agent-verifiable UI | accepted (no status line) |
| [0010](0010-automatic-processing.md) | Automatic on-device processing on capture completion | accepted (no status line) |
| [0011](0011-prewarm-engine.md) | Pre-warm resident engines on capture engagement | accepted (no status line) |
| [0012](0012-capture-accessibles.md) | Capture accessibles — Essential Key/hotkeys, notification, default assistant | accepted (no status line) |
| [0013](0013-desktop-ia-adoption.md) | Desktop IA adoption — For You / Library / Search / Setup tabs | accepted (no status line) |
| [0014](0014-floating-dock-setup-drilldown.md) | Floating bottom dock + Setup drill-down refinements | accepted (no status line); in-flow dock placement superseded by `0015` |
| [0015](0015-overlay-dock-pinned.md) | Overlay dock pinned to the bottom (ignores the keyboard) | accepted (no status line) |
| [0016](0016-search-dock-input.md) | Search-input dock mode (Search-tab exception to the pinned dock) | accepted (no status line) |
| [0017](0017-foryou-home.md) | For You becomes a home screen (no in-app capture) | accepted (no status line) |
| [0018](0018-no-headers-settings-compact-pills.md) | Headers removed, Setup renamed Settings, compact Library pills | Accepted (2026-12-11). Amends the tab label in ADR-0013 and the |
| [0019](0019-dock-height-parity.md) | Search dock and tab dock occupy identical bounds | Accepted (2026-12-11). Amends ADR-0016's fixed-field-height |
| [0020](0020-inspector-cleanup.md) | Inspector cleanup — no DETAIL/BODY headers, no HLC line, no AI-status chip | Accepted (2026-12-11). Amends the inspector anatomy in |
| [0021](0021-image-viewer.md) | Full-screen image viewer from the inspector (pinch/pan/double-tap) | Accepted (2026-12-11). Extends the inspector anatomy in |
| [0022](0022-voice-memo-player-yellow-restoration.md) | Inline voice-memo player in the inspector + Essential Yellow restoration for AI/Execute surfaces | Accepted (2026-12-11). Extends ADR-0020 (inspector anatomy) and |
| [0023](0023-card-meta-time-within-24h.md) | Capture cards drop the kind label; timestamp shows time within 24h | Accepted (2026-12-11). Amends the card anatomy in ADR-0013 |
| [0024](0024-card-inspector-kind-labels-removed.md) | No voice label on cards, icon transport in the player, no kind header in the inspector | Accepted (2026-12-11). Refines ADR-0022 (voice player) and |
| [0025](0025-inspector-title-stamp-yellow-transport.md) | Inspector title-side timestamp, no memo cue, yellow-dot transport | Accepted (2026-12-11). Refines ADR-0022 (player) and |
| [0026](0026-grey-transport-player-below-summary.md) | Grey icon transport at the left corner; player below SUMMARY | Accepted (2026-12-11). Amends ADR-0025's transport styling |
| [0027](0027-tight-player-no-section-headers.md) | Tight player cluster, corner-hugging timer, no SUMMARY/TAGS headers | Accepted (2026-12-11). Refines ADR-0026 (player) and the |
| [0028](0028-settings-visual-overhaul.md) | Settings visual overhaul — grouped panels, airy detail cards | Accepted (2026-12-11). Amends the Settings anatomy from |
| [0029](0029-models-embedded-equal-theme-pills-brain-icon.md) | Models embedded in Local AI; equal theme pills; brain glyph | Accepted (2026-12-11). Follows the Settings overhaul |
| [0030](0030-typography-cohesion-pass.md) | Cross-tab typography cohesion pass | Accepted (2026-12-11). Follows a four-tab audit (For You / |
| [0031](0031-collapsible-packs-floppy-active-models.md) | Collapsible pack cards, floppy glyph, stacked Active models | Accepted (2026-12-11). Refines the embedded Models content |
| [0032](0032-use-pack-auto-download.md) | "Use this pack" selects and auto-downloads; no Download missing | Accepted (2026-12-11). Amends ADR-0031 (collapsible packs). |
| [0033](0033-gesture-prewarm.md) | Pre-warm engines at capture-gesture decision time | Accepted (2026-12-11). Extends ADR-0011 (resident pre-warm). |
| [0034](0034-search-hug-rows-engine-always-on.md) | Search rows hug content; optional always-on engine | Accepted (2026-12-11). Amends ADR-0023/0030 (search rows) |
| [0035](0035-pairing-trash-modernization-back.md) | Pairing/Trash modernization + system-back returns | Accepted (2026-12-11). Completes the ADR-0028 settings |
| [0036](0036-settings-tightening-search-oneline-workspace-backup.md) | Settings tightening, one-line search previews, workspace backup | Accepted (2026-12-11). Follows maintainer feedback on |
| [0037](0037-configurable-essential-key-gestures.md) | Configurable Essential Key gestures | Accepted (2026-12-11). Extends ADR-0012 (capture |
| [0038](0038-screenshot-input-combos.md) | Screenshot actions always continue into text/voice input | Accepted (2026-12-11). Supersedes the action vocabulary of |
| [0039](0039-standalone-composer-activity.md) | Standalone composer activity for screenshot+input | Accepted (2026-12-12). Amends ADR-0038 (combo flows). Hardware-key/assistant entry points superseded by `0103`. |
| [0040](0040-composer-bottom-sheet-presentation.md) | Composer presented as a bottom sheet, not full-screen | Accepted (2026-12-12). Amends ADR-0039 (presentation only; |
| [0041](0041-composer-no-preview-equal-sheet-heights.md) | Composer drops the screenshot preview; equal sheet heights | Accepted (2026-12-12). Amends ADR-0040 (presentation). |
| [0042](0042-composer-message-row.md) | Composer as a message row (mode toggle + yellow send) | Accepted (2026-12-12). Amends ADR-0039/0040/0041 |
| [0043](0043-composer-no-launch-animation.md) | Composer appears instantly (no splash / window animation) | Accepted (2026-12-12). Amends ADR-0040/0042 presentation. |
| [0044](0044-composer-no-animation-flag.md) | No-animation launch for the composer (supersedes ADR-0043 diagnosis) | Accepted (2026-12-12). Supersedes ADR-0043. Amends |
| [0045](0045-composer-partial-height-window.md) | Composer is a partial-height window (no black bar) | Accepted (2026-12-12). Supersedes the bar-colour parts of |
| [0046](0046-composer-floating-dock.md) | Composer is a floating dock; no "saved" toast | Accepted (2026-12-12). Amends ADR-0040/0042/0045 |
| [0047](0047-composer-dock-search-height.md) | Composer dock matches search-dock height, centred | Accepted (2026-12-12). Amends ADR-0042/0046 presentation. |
| [0048](0048-recording-level-yellow-dots.md) | Recording indicator is the desktop yellow-dots level meter | Accepted (2026-12-12). Amends ADR-0042 presentation. |
| [0049](0049-composer-crop-presentation.md) | Nothing-style capture presentation with cropping | Accepted (2026-12-12). Amends ADR-0040/0042/0045/0046 |
| [0050](0050-crop-dim-partition-and-edge-stick.md) | Crop dims partition; dragged edges stick at limits | Accepted (2026-12-12). Bugfix amendment to ADR-0049. |
| [0051](0051-composer-motion.md) | Composer motion — shrink-in, dock glide, slide-right exit | Accepted (2026-12-12). Amends ADR-0049 presentation. |
| [0052](0052-deferred-save-and-entrance-motion.md) | Save on send only; entrance motion via Animatable | Accepted (2026-12-12). Amends ADR-0038/0039/0049/0051. |
| [0053](0053-level-segments-no-hint.md) | Square level segments; no voice hint label | Accepted (2026-12-12). Amends ADR-0048/0049 presentation. |
| [0054](0054-text-field-no-blue-highlight.md) | Text fields drop the blue focus highlight | Accepted (2026-12-12). Amends ADR-0042 composer field. |
| [0055](0055-meter-gain-cancel-reverse-gentler-entry.md) | 2× meter gain; cancel reverses entry; gentler entry spring | Accepted (2026-12-12). Amends ADR-0048/0051/0052 motion. |
| [0056](0056-aligned-deshrink-draw-phase-motion.md) | Screen-aligned deshrink; draw-phase animatable reads | Accepted (2026-12-12). Amends ADR-0051/0052/0055 motion. |
| [0057](0057-sequenced-dock-entry-thinning-crop-border.md) | Sequenced dock entry; crop border thins out on exit | Accepted (2026-12-12). Amends ADR-0049/0051/0055/0056 motion. |
| [0058](0058-hide-status-bar-in-composer.md) | Hide the status bar during the composer presentation | Accepted (2026-12-12). Amends ADR-0049 presentation. Hardware-key/assistant entry points superseded by `0103`. |
| [0059](0059-bar-insets-decoupled-from-composer-layout.md) | Composer layout decoupled from live bar insets | Accepted (2026-12-12). Amends ADR-0058 implementation. |
| [0060](0060-compositor-surface-shrink.md) | Compositor-surface shrink (draw-once SurfaceView + pre-decode) | Accepted (2026-12-12). Amends ADR-0051/0052/0056 motion |
| [0061](0061-image-padding-frame-radius.md) | More air around the shrunk image; rounded crop frame | Accepted (2026-12-12). Amends ADR-0060 presentation. |
| [0062](0062-composer-field-blend-type-toggle.md) | Composer field blends into the dock; Tt text toggle | Accepted (2026-12-12). Amends ADR-0042/0046/0054 composer details. |
| [0063](0063-composer-keyboard-stability-field-polish.md) | Composer image stable under keyboard; borderless field; placeholder baseline | Accepted (2026-12-12). Amends ADR-0049/0054/0059/0062 composer layout details. |
| [0064](0064-keyboard-toggle-meter-gain.md) | Clean keyboard toggle glyph; meter gain 3× | Accepted (2026-12-12). Amends ADR-0048/0055 (meter gain) and |
| [0065](0065-hold-to-talk-voice.md) | Hold-to-talk voice submit on key lift | Accepted (2026-12-12). Amends ADR-0042/0048 composer send flow |
| [0066](0066-processing-orbit-border.md) | Orbiting yellow border replaces the AI PROCESSING label | Accepted (2026-12-12). Amends ADR-0022/0024/0025/0026 display |
| [0067](0067-silent-processing-completion.md) | Processing completion is silent | Accepted (2026-12-12). Amends ADR-0020's completion-banner |
| [0068](0068-banner-dismiss.md) | Scaffold banner gets a dismiss button | Accepted (2026-12-12). Follows ADR-0067 (silent processing |
| [0069](0069-due-label-slots.md) | Dynamic due labels + predefined today slots | Accepted (2026-12-12). Amends the mobile port of desktop |
| [0070](0070-foryou-due-sections.md) | For You shows overdue / today / upcoming; events discarded | Accepted (2026-12-12). Amends ADR-0017's For You composition |
| [0071](0071-light-highlight-grey.md) | Light-mode highlights are grey, not black | Accepted (2026-12-12), Light value amended by ADR-0072 |
| [0072](0072-grey-strong-highlight.md) | One darker grey level for highlights (`greyStrong`) | Accepted (2026-12-12). Amends ADR-0071's Light value. Light value superseded by `0074`. |
| [0073](0073-light-highlight-white-ink.md) | White ink on the Light highlight grey | Accepted (2026-12-12). Amends ADR-0071/0072's Light ink. Light value superseded by `0074`. |
| [0074](0074-light-highlight-yellow.md) | Light highlights are Essential Yellow with ink text | Accepted (2026-12-12). Supersedes the Light values in |
| [0075](0075-backup-import-trash-retention.md) | Backup import (merge) + Trash retention & empty-trash | Accepted (2026-12-12). Completes ADR-0036's backup pair |
| [0076](0076-capture-list-paging.md) | Capture list paging, workspace kind counts, hybrid search | accepted (2026-12-12) |
| [0077](0077-ci-parity-signed-releases.md) | CI gate parity and signed release builds | accepted (2026-12-12) |
| [0078](0078-device-verification-codification.md) | Codify physical device verification | accepted (2026-12-12) |
| [0079](0079-collections-ui.md) | Collections on mobile — filter pills, create/manage sheet, inspector membership | accepted (2026-12-12) |
| [0080](0080-light-status-bars-accessibility.md) | System-bar icon appearance follows the app palette; accessibility pass | accepted (2026-12-12) |
| [0081](0081-model-presets.md) | Named model presets replace loose per-task overrides | accepted (2026-12-12) |
| [0082](0082-combined-packs-manage-imported-files.md) | Lite + Standard combined into one pack box; imported files behind a manage toggle | accepted (2026-12-12) |
| [0083](0083-local-ai-spacing-density.md) | Local AI spacing density: divider groups tighten to sm, page cards to md | accepted (2026-12-12) |
| [0084](0084-capture-organisation-engine-configuration.md) | Capture settings reorganised into four blocks (Intelligence toolkit demoted to optional); basic Engine configuration card in Local AI | accepted (2026-12-12) |
| [0085](0085-engine-configuration-advanced-dropdown.md) | Engine configuration becomes a collapsed-by-default advanced dropdown ("Advanced"/"Customised" header) | accepted (2026-12-13) |
| [0086](0086-inspector-parity.md) | Inspector parity: extracted links, linked tasks (toggle/delete tombstone), derived smart rows/counts, inline title/body edit, tag-tap search (related cut as bloat) | accepted (2026-12-13) |
| [0087](0087-design-sync-register.md) | Living mobile↔desktop parity register (`docs/DESIGN_SYNC.md`): same / different-form / open-gap / divergence / platform-only classifications + decision checklist | accepted (2026-12-13) |
| [0088](0088-pairing-code-text-transfer.md) | Pairing code as copyable text + paste entry on mobile (desktop↔phone code transfer for the LAN gate) | accepted (2026-12-13) |
| [0089](0089-clipboard-capture.md) | Clipboard capture: foreground suggestion probe + banner (text + image), desktop parity in mobile form | accepted (2026-12-13) |
| [0090](0090-vault-merge-on-pairing.md) | Vault conflict on pairing: merge (re-seal log to peer vault) or erase phone, user chooses | accepted (2026-12-13) |
| [0091](0091-pairing-payload-v2-compact.md) | Pairing payload v2: compact binary ESSA2 (v1 decode retained) for scan reliability | accepted (2026-12-13) |
| [0092](0092-in-app-self-update.md) | In-app self-update from public GitHub releases (stable/latest channels, checksum-verified, PackageInstaller); repo made public 2026-12-14 | accepted (2026-12-14) |
| [0093](0093-spacing-rhythm-unification.md) | Spacing rhythm unification: ADR-0083 tight-group rhythm generalized app-wide (xs pairs / sm clusters+dividers / smd header→control / md padding+between-card); token values unchanged | accepted (2026-12-14) |
| [0094](0094-composer-yellow-bar-card-radius.md) | Official-reference rework (1): composer becomes a full-width yellow stadium bar (ink-on-yellow, ink send circle); mobile-only card radius 20dp vs desktop 8dp | accepted (2026-12-14); §2 superseded by 0095 |
| [0095](0095-canonical-radius-20.md) | Canonical `radius.medium` overwritten 8 → 20 on both platforms (desktop TOKENS.toml + mirror, mobile token); ADR-0094 radius divergence closed, same radius scale restored | accepted (2026-12-14) |
| [0096](0096-backup-media-folder.md) | Backup gains default-on media export: sidecar `media/<hash>` folder beside unchanged `backup.json` v1, folder-based verified import; mobile-ahead of desktop's records-only exporter | accepted (2026-12-14) |
| [0097](0097-homescreen-widgets.md) | Homescreen widgets (2×2): most-upcoming-task (live vault read, no plaintext snapshot) + Text/Voice quick capture via the standalone composer’s new no-screenshot branch; framework RemoteViews, no new dependency | accepted (2026-12-14) |
| [0098](0098-prompt-writing-style-divergence.md) | Mobile extraction prompt gains a writing-style block (divergence) | accepted (2026-12-15); converged into shared Prompt v9 (`docs/DESIGN_SYNC.md`) |
| [0099](0099-task-reminders.md) | Opt-in due-task reminders (exact-alarm chain) | accepted (2026-12-15) |
| [0100](0100-mpl-uniffi-review.md) | MPL-2.0 `uniffi` review — Larger Work under GPL-3.0 permitted, distribution duties recorded | accepted (2026-12-15) |
| [0101](0101-gpu-backend-spike.md) | GPU backend spike — Vulkan crashes, OpenCL slower than CPU; CPU remains the shipped engine | accepted (2026-12-15) |
| [0102](0102-power-button-tap-to-talk.md) | Power-button assistant is tap-to-talk; hold-to-talk governs the Essential Key only | accepted (2026-12-15) |
| [0103](0103-native-overlay-composer.md) | Native system overlay composer for gesture/assistant capture (TYPE_ACCESSIBILITY_OVERLAY + TYPE_VOICE_INTERACTION; activity retained as fallback) | accepted (2026-12-18). Supersedes ADR-0039/0058 for hardware-key and assistant entry points |
| [0104](0104-litert-lm-runtime-0.21-kotlin-2.4.md) | LiteRT-LM runtime 0.21.0 + Kotlin 2.4.21 — Gemma 4 E2B bundle needs the format-1.9 loader | accepted (2026-12-19) |
| [0105](0105-local-api-mcp-endpoint.md) | Local read-only HTTP + MCP endpoint crate — zero-axum hyper 1.13.1 (zero new crates), `has_active_asset`/`trashed_at` blob gating | accepted (2026-12-21) |
| [0106](0106-local-api-v2-mutable-scopes.md) | Local API v2 — opt-in `write`/`update`/`delete` scopes (default OFF = v1 contract), shared mutation layer, post-lock mutation observer, structured `scope_disabled` on both surfaces, zero new crates | implemented + live-verified (2026-12-21) |
| [0107](0107-vault-key-lifecycle-and-v1-limits.md) | Vault-key lifecycle — v1 Keystore-wrapped storage + explicit revocation/recovery limits documented (no revocation, uninstall loses key without a paired peer, `backup.json` is not key recovery); encrypted recovery export + rotation UX proposed for v2 | accepted (2026-12-21); v2 envelope ratified later by ADR-0110 (2026-12-28) |
| [0108](0108-first-install-onboarding.md) | First-install onboarding — 4-step tour (Local Models, Capture, Sync, Local API), scaffold-owned `ModelsController`, post-auth `ClientActivityObserver`, MCP exit safety | accepted (2026-12-21) |
| [0109](0109-hybrid-semantic-search-and-ask-vault.md) | Local-only hybrid semantic search (`0009_local_search_index.sql`, expanded FTS5 + `capture_embeddings`, optional GGUF embedder via `llama.cpp`, RRF) & Search-tab grounded Ask Vault | accepted (2026-12-22) |
| [0110](0110-vault-key-recovery-and-rotation.md) | Vault-key recovery envelope (ESSAKEY1) + rotation UX — Argon2id KDF (`argon2` 0.6, the one crate this adds), XChaCha20-Poly1305 sealing, hard invariants, Step 2b plan | accepted (2026-12-28); core codec + FFI shipped (Step 2b-1), Settings → Sync UI and the desktop shared-vector run open |
| [0111](0111-meeting-mode-phase-1.md) | Meeting/Tape Mode Phase 1 Slice A — streaming chunked WAV reader, Map-Reduce pipeline, additive chunked whisper C ABI (cancel/progress callbacks), streaming blob ingest + `save_meeting_note`; §8 mobile fast entries, §9 Tape Mode (canonical `tape` tag + `meeting` read-compat, marker-agnostic `TapeKind` classifier, four Map/Reduce variants on one `key_points` schema, pure-timestamp marker emphasis, retained Android IDs); zero new deps, zero migrations, zero wire changes | accepted (2026-12-28); slices 1 and 3 shipped on mobile, desktop mirror (Slice C) open |
| [0112](0112-tape-speaker-diarization-voice-id.md) | Tape Speaker Diarization, Local Voice ID, and Settings > Tape — shared `0010_tape_speakers.sql`, pure `essencia_core::diarization`, CRUD stores + UniFFI, `TapeKindPreference`, live `Settings > Tape` (`Default tape type` + `Saved voices`); `sherpa-onnx` + WeSpeaker ResNet34-LM selected for Slice 2 (`CAM++` rejected); zero new deps, zero wire changes | accepted (2026-12-30); Slice 1 implemented |
| [0113](0113-tape-aware-ask-vault-and-ask-this-tape.md) | Tape-Aware Ask Vault & Ask This Tape — pure `essencia_core::tape_ask` (excerpt scoring/selection, `TAPE_ASK_SYSTEM_PROMPT`, `[MM:SS]` citation parser), additive UniFFI (`selectTapeExcerptForAsk`/`buildTapeAskPrompt`/`extractCitedTimestampsMs`), and the Mobile Ask Vault upgrade (targeted tape excerpts + `[n] Title · MM:SS` seek citations); Prompt v3.3, Guards A–C, and migrations untouched | accepted (2026-12-30); Slice 1 (Steps 0–4 + 6) implemented, Step 5 + desktop mirror open |
| [0114](0114-voice-id-and-tape-segments-sync.md) | Voice ID and Tape Segments Bidirectional Sync — zero-migration `("collection", "speaker_profile:<id>")` log encoding, `Capture.tape_segments` in the AI dual-stamp group (`None` preserves, `Some([])` clears), convergent `is_self` winner rule, tombstone voiceprint zeroing, FK-safe out-of-order segment apply, WeSpeaker model-space caveat | accepted (2027-01-02); Mobile core + golden vectors landed (ADR-0114 / Desktop ADR-0014) |
