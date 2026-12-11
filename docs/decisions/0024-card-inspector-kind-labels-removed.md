# ADR-0024: No voice label on cards, icon transport in the player, no kind header in the inspector

Status: Accepted (2026-12-11). Refines ADR-0022 (voice player) and
ADR-0023 (card meta stamp); layout from the previous turn (timestamp
beside the title, uniform search rows) is unchanged.

## Decision

- **Library cards carry no voice-memo label at all.** The duration
  cue row (`MM:SS · voice`, later split full-width in the same
  session) is removed entirely; a voice card is title + preview
  like any other card. Duration and playback live in the inspector.
- **Inspector transport is an icon, not a labelled button.** The
  player row leads with a 48dp play/pause icon button (new bundled
  vectors `ic_play`/`ic_pause`), tinted `textMuted` — the same grey
  as the `MM:SS / MM:SS` readout beside it. TalkBack labels stay
  ("Play voice memo" / "Pause voice memo").
- **No kind header in the inspector.** The meta line drops its
  `NOTE ·`/`IMAGE ·`/`VOICE ·` prefix and shows the date stamp
  alone (consistent with ADR-0023 cards). The player's honest
  status cue (`<duration> voice memo · saved locally` / `not on
  this device`) remains — it describes the audio file's presence,
  which the player itself depends on.

Device-verified: grey play→pause icon toggle with advancing
readout/seek, header-free inspector meta, label-free voice cards.
