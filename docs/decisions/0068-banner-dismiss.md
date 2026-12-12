# ADR-0068: Scaffold banner gets a dismiss button

Status: Accepted (2026-12-12). Follows ADR-0067 (silent processing
completion left the remaining notices — direct-action confirmations
and the CPU-gate fallback warning — as the banner's only tenants).

## Context

Maintainer request (2026-12-12): add a dismiss button to the
top-of-scaffold banner ("the toast"). Notices/errors there are
never auto-cleared, so once shown they occupied the top of every
tab until replaced by the next message.

## Decision

- `EssenciaBanner` gains an optional `onDismiss: (() -> Unit)?`
  (default null = unchanged): when set, a muted `ic_close` glyph
  renders in a 48dp circular hit area at the message row's right
  end, labelled "Dismiss" for TalkBack. The caller owns clearing
  its state.
- Only the scaffold banner (MainActivity's error/notice) passes
  it — clearing `processor.error` / `processor.notice`. In-screen
  banners (Trash, Pairing, Models, backup) keep the plain form;
  they leave with their screen and dismissing them would hide
  errors whose owning state lives on that screen.
- Dismissal is purely visual-state: nothing is retried, undone,
  or marked read elsewhere. A new notice/error replaces a cleared
  one normally.
