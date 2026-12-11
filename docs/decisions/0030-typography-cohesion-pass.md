# ADR-0030: Cross-tab typography cohesion pass

Status: Accepted (2026-12-11). Follows a four-tab audit (For You /
Library / Search / Settings) of type size, weight, family, and ink.

## Decision

One capture-title treatment app-wide, and Settings type brought back
to the shared tiers (spacing stays airy — only the type tier drops):

- **Search titles are SemiBold** like Library cards (were regular);
  capture titles — Library card, Search row, inspector sheet — all
  use `textPrimary` ink (were `textDisplay` on card/search/sheet;
  identical in Dark/ExtraDark, `#1C1C1C` vs `#111111` in Light). The
  For You hero count keeps `textDisplay` as a display metric.
- **Search timestamp moves to the title row**, right-aligned mono
  caption like Library (was its own line under the preview). The
  preview's reserved 2-line rendering keeps rows uniform.
- **Settings titles drop md (18sp) → body (14sp) SemiBold**: root
  rows, detail card titles, switch-section titles, back header, and
  the embedded models titles (pack headers too). About's title drops
  lg → md. Row-level labels under those titles (storage rows, peer
  names, model/custom names) demote SemiBold → regular so card
  titles still lead. Result: Settings root and detail pages each use
  exactly 3 sizes (body / small / caption), matching Library/Search,
  and no longer read as the loudest tab.
- **Root trailing values are tabular mono** (theme, Auto/Manual,
  On/Off, total bytes, paired count, version) — byte counts and
  versions were sans while detail-page values were already mono.
- **For You event locations** use `textSecondary` like every other
  small description (were the one-off lighter `textMuted`).
- **For You hero label lg → md** beside the display-size count.
  The home hero screen is the documented exception to the max-3-sizes
  budget (display metric + label tier + body + meta tiers); no other
  screen may exceed 3.

Re-recorded the three DesktopCaptureCard Paparazzi goldens (ink
token change; Dark values are the same hex, diff was
antialiasing-level ~0.2% of pixels, eyeballed).

Device-verified: Search rows now mirror Library cards (bold title,
stamp at title-right, uniform heights), Settings root/detail quieter
with mono values and unchanged airy spacing, hero label calmer.
