# ADR-0028: Settings visual overhaul — grouped panels, airy detail cards

Status: Accepted (2026-12-11). Amends the Settings anatomy from
ADR-0013/0014 (grouped menu → drill-down kept; presentation rebuilt).

## Decision

- **Root = two grouped panels** under mono section labels —
  `PREFERENCES` (Appearance / Local AI / Capture) and
  `DEVICE & DATA` (Storage / Sync / About) — replacing the single
  six-row card. Each row is a tall (≥64dp) tappable unit: 48dp icon
  tile on `surfaceRaised` with a hairline border, `md` semibold
  title, one-line `small` subtitle, a live trailing current value
  (theme choice, Auto/Manual, accessibility On/Off, total storage,
  paired count, version), and the chevron. Hairlines are inset to
  the text column (past the icon tile). New bundled glyphs:
  `ic_appearance`, `ic_local_ai`, `ic_storage`, `ic_sync`,
  `ic_about` (Capture reuses `ic_capture`).
- **Detail pages split one-section-per-card** with `lg` (24dp) card
  padding and `lg` gaps between cards, replacing the single crammed
  card whose sections sat 8–16dp apart:
  - Capture → five cards (Essential Key / Volume-down shortcut /
    Free the single press / Assistant action / Capture notification).
  - Local AI → automatic-processing card + engine-check card.
  - Storage → breakdown card (Models/Audio/Database rows, label
    left, tabular-mono size flush right, hairlines between) + Trash
    card.
  - Sync → this-device card (device id in a copyable mono panel) +
    paired-devices card + actions card (Sync now / Pair device now
    separated by `md` — previously stacked touching).
  - Appearance keeps one card but gains a description, `lg` spacing
    before the pills, and a hairline above the Extra Dark section.
  - About gets a large `Essencia` title with the version as a mono
    line under it.
- **Switch sections are title-row + full-width description.**
  The description no longer sits in a weighted column beside the
  switch (which squeezed it narrow); the switch row carries only
  the title, and the copy runs the card's full width below it.
- **Buttons go full-width in detail pages** (`Secondary`, except
  Sync now stays the screen's one `Primary`). Mono readouts (engine
  check, device id, ADB commands) move into raised sub-panels
  (`SettingsMonoPanel`), still copyable.
- **Back header upgraded:** the arrow sits in a 48dp raised tile;
  "Settings" is `md` semibold with the mono uppercase group label
  stacked under it; `xl` space before the first card.
- `EssenciaCard` gains an optional `padding` parameter (default
  `md`, unchanged for existing callers); Settings passes `lg`.

Device-verified in Dark and Light: uniform root rows with correct
live values, Capture's five cards scrolling cleanly, switch
descriptions full-width, Sync actions separated, Storage breakdown
flushed right.
