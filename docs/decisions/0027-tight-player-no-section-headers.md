# ADR-0027: Tight player cluster, corner-hugging timer, no SUMMARY/TAGS headers

Status: Accepted (2026-12-11). Refines ADR-0026 (player) and the
inspector anatomy from ADR-0020.

## Decision

- **Transport row clusters with the seek rail.** The play/pause
  glyph and the readout center-align on one shared row center
  line in their row, the row-to-rail
  spacer drops `sm` → `xs`, and the rail sits at the top of its
  48dp hit zone (`xs` below the row) instead of its vertical
  center. Touch targets are unchanged (48dp button, 48dp seek
  zone); only the visual grouping tightened.
- **The readout hugs the right corner.** It lost its
  `weight(1f, fill = false)` modifier — with the weighted spacer
  before it, the fixed-format `MM:SS / MM:SS` text now ends flush
  at the content's right edge (aligned with the rail's end),
  instead of floating short of it.
- **The glyph hugs the left corner the same way.** Both transport
  vectors were redrawn with a shared 5dp path inset and the icon
  is offset by that inset, so the play triangle / pause bars start
  exactly at the content's left edge (aligned with the text and
  the seek rail's start), instead of floating ~5dp short of it.
- **No SUMMARY/TAGS headers in the inspector.** The section labels
  are removed; the summary text and tag chips remain, keeping
  their section spacing. (SUMMARY/TAGS labels elsewhere — e.g.
  none needed changing — were out of scope.)

Device-verified: glyph + timer clustered directly above the rail,
timer flush right, header-free summary/tags, playback unaffected.
