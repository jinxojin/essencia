# ADR-0035: Pairing/Trash modernization + system-back returns

Status: Accepted (2026-12-11). Completes the ADR-0028 settings
visual overhaul for the two scaffold-level sub-screens it left
behind, and fixes their back behavior.

## Context

Trash and Pairing kept their pre-overhaul anatomy: oversized
`xl`/`textDisplay` titles, text "Back" buttons (Trash had no screen
padding at all), raw status chips and id lines, loose sections. And
system Back exited the app: both are full-screen swaps in
`MainActivity` with no `BackHandler`, and returning via their Back
buttons landed on the Settings root because the drill-down page
state lived inside `SettingsScreen`, which unmounted during the swap.

## Decision

- **Shared back header.** The Settings detail back header (arrow in
  a raised tile + "Settings" body SemiBold + mono group label) is
  extracted to `components/EssenciaBackHeader` and used by Settings
  details, Trash ("STORAGE"), Pairing ("SYNC"), and the Trash
  no-workspace fallback. Titles are gone; the header names the place.
- **System Back returns.** `MainActivity` registers a `BackHandler`
  per swap (`showTrash`/`showPairing` → false). The scanner activity
  and the pairing confirm dialog still consume Back first while up.
- **Hoisted drill-down page.** `SettingsScreen` takes
  `pageName`/`onPageChange` from the scaffold, so Trash/Pairing
  returns land on the Storage/Sync detail page (and tab switches no
  longer reset the drill-down either).
- **Trash cards** mirror Library/Search (ADR-0030/0034): SemiBold
  title + mono stamp at title-right (the raw `TRASHED …` chip is
  gone), one hug-content preview (summary else body; the old
  body+summary duplication dropped), right-aligned Restore /
  Delete-forever actions. Restore/purge failures now surface in a
  copyable error banner instead of being swallowed; the confirm
  sheet drops its HLC id line.
- **Pairing sections** become `lg`-padding cards (SHOW CODE with a
  centered QR, SCAN with a full-width Primary button, PAIRED DEVICES
  peer cards with the empty state carded); the confirm dialog title
  drops to the body SemiBold tier. Pairing logic, fingerprint
  confirm rules, and vault adoption are untouched.
