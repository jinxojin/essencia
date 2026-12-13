# ADR-0089: Clipboard capture — foreground suggestion probe (desktop parity, mobile form)

Status: accepted (2026-12-13)

## Context

Desktop ships clipboard capture: a focus auto-probe reads the
clipboard text (trimmed, capped at 4,096 chars), shows a
`CLIPBOARD DETECTED` banner with a 240-char preview, and
Capture/Dismiss settle it — captured or dismissed text is deduped
for the session. A persisted toggle (`clipboard_suggest_enabled`,
default on) gates the probe. Mobile had share-sheet intake only;
the design-sync register carried clipboard capture as an open gap.

Platform constraint (verified against the Android contract):
since Android 10, only the foreground app (or the default IME)
may read the clipboard. There is no background clipboard
monitoring on mobile — any mobile form must probe while Essencia
is focused, which is exactly the moment the user opens the app.

## Decision

Mobile form of the same job:

1. **Foreground probe.** On every resume to the foreground
   (cold start included — the lifecycle observer replays
   `ON_RESUME`), the scaffold-owned processor probes the primary
   clip when the suggestion toggle is on. Results are
   sequence-guarded (stale probes dropped, desktop parity) and
   an empty/unreadable clip leaves a showing suggestion alone.
2. **Suggestion banner.** A scaffold-level `CLIPBOARD DETECTED`
   card (section label + mono "Clipboard" source, mono preview
   capped at 240 chars for text, `Copied image` for images)
   renders above every tab, like the recording chrome — the
   mobile placement of desktop's For You/Library banner.
   Actions: **Capture to library** (Secondary) / **Dismiss**
   (Ghost); never the screen's Execute slot.
3. **Capture semantics.** Saving is **silent** — no notice
   banner (maintainer request 2026-12-13; the suggestion
   disappearing is the confirmation, ADR-0067 pattern; save
   errors still surface). Text saves as a note through the
   share-text intake (`saveNote`; title = first line ≤60 chars,
   fallback `Clipboard note`). The stored body is the *full*
   clipboard text re-read at tap time (still foreground),
   falling back to the 4,096-char probe text — the probe cap
   protects UI state, it does not truncate user data (recorded
   mobile form difference from desktop, whose capture body is
   the probe-capped text). Images (mobile-ahead of desktop's
   text-only probe) stream by content URI into the blob store
   via the shared-image intake, same as share-sheet images.
4. **Dedup.** Dismissed or successfully captured content is
   remembered by SHA-256 key (text / image URI) and **persisted
   across restarts** (recent 100 keys, digests only — clipboard
   plaintext is never stored; maintainer request 2026-12-13,
   strengthening desktop's in-memory-only dedup), and never
   re-suggested; different content replaces the suggestion.
   A failed save restores the suggestion and does not mark the
   key handled. (The "Moved to Trash" notice was likewise
   removed the same day at maintainer request: trashing is
   silent, the card leaving the list is the confirmation.)
5. **Toggle.** Settings > Capture > "Clipboard suggestions"
   (Other capture methods card), persisted in
   `capture_accessibles` prefs, **default on** (desktop parity).
   Turning it off clears a showing suggestion immediately;
   turning it on probes at once.
6. **Privacy.** Clips flagged sensitive
   (`EXTRA_IS_SENSITIVE`, password managers) are never read —
   no suggestion, no preview. Text is only read when the clip
   advertises a text type (an image clip must not surface its
   URI as "text"). The probe never runs in the background, in
   lock-step with the platform rule; no new permission.

No core/FFI change: captures are ordinary note/image records.

## Consequences

- Any entry that foregrounds Essencia (launcher, QS tile,
  notification Open, gesture Open) is also a probe moment, so
  copied content surfaces without extra UI.
- The ADR-0017 "no in-app capture" rule is untouched: the
  banner is a suggestion for outside content, not a compose
  surface, and it lives at scaffold level rather than on
  For You (whose sections stay hero → overdue → today →
  upcoming only).
- Image-clip capture depends on the copying app granting URI
  read access to the foreground app (standard for
  `content://` clips); a denied read surfaces the existing
  save-error banner and keeps the suggestion.
