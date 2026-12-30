# ADR-0113: Tape-Aware Ask Vault and Ask This Tape

Status: accepted (2026-12-30) — Slice 1 lands Steps 0–4 and 6: the
pending device-backlog record, the pure `essencia_core::tape_ask`
module (excerpt selection, tape prompt builder, citation parser), the
additive UniFFI surface, and the Mobile Ask Vault upgrade with targeted
tape excerpts and clickable `[n] Title · MM:SS` audio-seek citations.
Step 5 ("Ask This Tape" — the inspector entry point that asks one tape)
stays open for a later slice; the desktop mirror follows the
coordination protocol in `docs/PRINCIPLES.md`.

Related: ADR-0109 (hybrid search + Ask Vault), ADR-0111 (Tape Mode),
ADR-0112 (tape speaker diarization), `docs/DESIGN_SYNC.md`.

## 1. Context

A tape capture carries a speaker-attributed transcript (`tape_segments`,
ADR-0112) that can run to hours. The Ask Vault (ADR-0109 §5) grounds
answers on retrieved captures, but its prompt builder truncates each
capture text at 1,200 chars from the head — a question about minute 40
of a 60-minute tape never reaches the model, and the answer cannot point
the user at the moment that answers it.

## 2. Decisions

### Pure core module (`essencia_core::tape_ask`)

- Compiles unconditionally (`--no-default-features`, zero
  rusqlite/uniffi) so desktop reuses the same contract.
- Types: `TapeAskAnchor { start_ms, speaker_label }`,
  `TapeAskExcerpt { text, best_timestamp_ms, best_speaker,
  matched_anchors }`, `TapeAskPrompt { system_prompt, user_prompt,
  included_anchors }`.
- Tokenizer: Unicode lowercase alphanumeric tokens of 2+ chars, minus
  common English glue words. Short non-stopwords (`ai`, `db`, `ui`) and
  non-ASCII words survive.
- Scoring per turn: exact token match +3, substring/prefix hit of a
  4+ char token +1; a question token that word-matches the speaker label
  adds +4, or +6 when at least one content token also hit.
- Selection: top 3 non-overlapping ±1-turn windows, merged and ordered
  chronologically; `...` separates disjoint windows. Zero-match falls
  back to summary + leading turns and reports no anchor (honesty rule:
  never fabricate a seek offset or speaker).
- Prompt: `TAPE_ASK_SYSTEM_PROMPT` demands inline `[MM:SS]` citations,
  speaker names, and honest abstention. Full verbatim transcript when it
  fits `max_context_chars`, else up to 6 ±1 windows. The last 2 prior
  session turns append before the question.
- `extract_cited_timestamps_ms`: unique `[MM:SS]` / `[H:MM:SS]` stamps
  in first-appearance order; `[1]`, `[T2]`, and out-of-range stamps
  (`[99:99]`) never enter the list.

### Additive UniFFI surface

- `TapeAskAnchorFfi`, `TapeAskExcerptFfi`, `TapeAskPriorTurnFfi`,
  `TapeAskPromptFfi`; `CoreHandle::select_tape_excerpt_for_ask`,
  `CoreHandle::build_tape_ask_prompt`; top-level
  `extract_cited_timestamps_ms`. No wire, schema, or migration change
  (`0009`/`0010` untouched).

### Mobile Ask Vault upgrade

- `AskVaultBackend.resolveTapeExcerpts` (default: none) — the production
  backend calls `selectTapeExcerptForAsk(id, question, 1_200)` per tape
  capture; the excerpt replaces the head-truncated transcript context in
  the prompt, and the anchors populate `AskVaultUiState.captureAnchors`.
- Source pills read `[n] Title · MM:SS` when anchored; the tap passes
  `(capture, seekMs)` to the scaffold, which hands `initialSeekMs` to
  `CaptureInspectorSheet` — the sheet applies it once on audio load
  through the existing marker-seek path (`seekRequest`/`seekNonce`).

### Frozen surfaces untouched

- Tape Prompt v3.3 (`crates/essencia-inference/src/prompt.rs`) and
  Guards A–C unchanged. Zero new Cargo crates, zero new Gradle
  dependencies.

## 3. Consequences

- **+** A tape question now grounds on the turns that answer it, and a
  citation tap lands the user at the moment — on-device, no network.
- **+** The honesty rule keeps unmatched tapes anchor-free; the UI never
  shows a fabricated seek offset.
- **+** Desktop can reuse the pure module unchanged (`--no-default-features`).
- **−** Desktop mirror and the Step 5 "Ask This Tape" inspector entry
  stay open; the physical device backlog (6 rows) awaits the next
  connected pass (`docs/DEVICE_VERIFICATION.md`).
