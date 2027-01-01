---
name: essencia-ste100-copy
description: Use when writing or editing user-facing Essencia copy — README.md, SECURITY.md, CONTRIBUTING.md, android/README.md, on-screen strings, button labels, error text, dialog bodies, and release notes. Enforces ASD-STE100 (Simplified Technical English) rules, the Essencia Technical Dictionary, cause+next-action errors, and imperative 1-3 word labels.
---

# Essencia STE100 Copy Skill

Essencia copy follows **ASD-STE100 (Simplified Technical English)** — Issue 7
rules adapted for software UI. The goal is one plain meaning per sentence, so
a reader who is tired, distracted, or reading a second language gets the same
instruction the writer intended.

This skill owns **word choice and sentence shape only**. Token values, layout,
and touch targets stay in `.agents/skills/essencia-compose-design/SKILL.md` and
`.agents/skills/essencia-mobile-ui/SKILL.md`.

Load this skill **before** writing any user-facing string. Run the mechanical
linter after: `python3 scripts/check-ste100-docs.py` (see §5).

## §1 Core rules — violation is a bug, never a taste choice

1. **Sentence length: max 25 words** in public Markdown docs. Split at the
   first conjunction or comma. Target 15 words.
2. **One idea per sentence.** No nested clauses, no semicolon chains, no
   em-dash asides that add a second thought.
3. **Active voice.** The reader or the app acts. "Essencia saves the capture"
   — never "the capture is saved by Essencia".
4. **Imperative mood for instructions.** "Open Settings." "Tap **Save**."
   Never "You should open Settings" or "Settings can be opened".
5. **UI labels: 1-3 words, imperative, no arrow.** A button says **Save**,
   **Delete capture**, **Try again** — never "Save →", "Proceed", "Continue
   to next step", "OK, got it".
6. **Noun clusters: max 3 words.** "capture history list" is fine.
   "capture-inspector-sheet-processing-state-row" is not. Split it.
7. **Tense: present.** Describe what the app does now, never what it
   "will now support" or "has been updated to do".
8. **Numbers stay exact.** Never "several", "many", "a lot". Write `7` or
   `25 words`. Use tabular figures for counts and timers (compose rule).
9. **No marketing verbs.** Banned: seamless, robust, powerful, intuitive,
   elegant, blazing, magic, smart, best-in-class, world-class. Describe the
   observable behaviour instead.
10. **One term per concept.** See §2. Never alternate "capture" and
    "record" for the same action.

## §2 Essencia Technical Dictionary

The left column is approved. The right column is banned in user-facing copy.
Use the approved term every time, even when the banned one reads smoother.

| Concept | Approved (use this) | Do NOT use |
| --- | --- | --- |
| A saved note, task, or link | capture | record, entry, item, artifact, artefact |
| The quick text/voice box | composer | input box, edit box, input sheet |
| The list of captures | Library | archive, repository, vault list |
| Find captures by text | Search | query, lookup, filter-by-text |
| Group captures | Collection | folder, bucket, group |
| Remove for 30 days | Move to Trash | soft delete, archive |
| Remove for good | Delete permanently | purge, wipe, destroy, hard delete |
| Bring a capture back | Restore | undo, recover, un-delete |
| Another device | paired device | peer, node, endpoint, buddy |
| Send data between devices | sync | upload, push, transfer, cloud sync |
| Mailbox that holds sync data | mailbox | server, backend, cloud |
| On-device AI | on-device AI | cloud AI, GPT, ChatGPT, "AI magic" |
| Speak and save | hold to talk | voice capture, speech mode |
| Write text and save | text capture | typing mode |
| The app's own settings | Settings | preferences, options, config |
| Model files | model pack | model bundle, weights pack |
| Local HTTP/MCP surface | Local API | API server, daemon, service |
| Error text | error | exception, failure state, fault |
| Progress readout | status | state machine status, progress state |
| Wait for a result | Wait. | Loading…, Please wait, Hang tight |
| Do it again | Try again | Retry later, Re-run, Redo |
| Leave the current sheet | Close | Dismiss, Cancel out, X |
| Confirm and apply | Save | Apply changes, Confirm, Submit |
| Throw the change away | Discard | Abort, Drop, Nix |

### Technical nouns stay untranslated and unpluralised

`capture`, `composer`, `Library`, `Search`, `Collection`, `Trash`, `sync`,
`mailbox`, `pairing`, `model pack`, `Local API`, `Essential Key`. Do not add
an article where none is needed, and do not invent a plural ("captures" is
fine; "capture items" is not).

## §3 Error copy: cause, then next action

Every error names **what failed** and **what the reader can do now**. Never
stop at the cause. Never blame the reader.

Bad (cause only, no action):

> `Sync failed: network error.`

Good:

> `Sync failed. Check your network, then tap **Try again**.`

Bad (blames the reader):

> `You entered an invalid date.`

Good:

> `Enter a real date. 2026-02-31 does not exist.`

Rules for every error string:

- Name the failed action in the first sentence.
- Give the next action as an imperative in the second sentence.
- Name the exact control the reader must tap, in **bold**.
- Keep it copyable and selectable (repo rule: honest copyable status).
- Never print a secret, a token, a key, a path outside the app, or a stack
  trace into user-facing copy.

## §4 Before / after

| Before | After | Why |
| --- | --- | --- |
| `Save →` | `Save` | No trailing arrow on a label. |
| `Proceed to pairing` | `Pair a device` | Marketing verb; 4 words. |
| `The capture is being processed by the on-device model.` | `Essencia processes the capture on-device.` | Passive; 10 wasted words. |
| `Please wait while we synchronise your captures with the remote mailbox service.` | `Sync is running. Keep the screen open.` | 14 words; "please" and "remote service" are noise. |
| `Something went wrong. Please try again later.` | `Save failed. Check your network, then tap **Try again**.` | No cause, no action, no control. |
| `You can configure your local API server settings in the options.` | `Open Settings > Local API.` | 14 words; wrong nouns. |
| `Elegant, seamless capture from any app.` | `Capture text from any app.` | Two marketing verbs, no behaviour. |
| `Records are stored locally and optionally synced.` | `Essencia stores captures on-device. Sync is optional.` | Banned noun "records"; passive second half. |
| `Delete permanently? This cannot be undone.` | `Delete this capture for good? You cannot undo it.` | "Permanently" alone reads as a status, not an action. |
| `Retry later` | `Try again` | Dictionary term. |

## §5 Mechanical check

```sh
python3 scripts/check-ste100-docs.py                  # docs + Kotlin UI strings + fastlane changelogs
python3 scripts/check-ste100-docs.py --docs-only      # Markdown + fastlane only
python3 scripts/check-ste100-docs.py --file PATH      # tag-message draft (repeatable)
python3 scripts/check-ste100-docs.py --report-only    # never fail the gate
python3 scripts/check-ste100-docs.py --self-test      # offline rule engine test
```

Escape hatch for a line that must stay verbatim (a quoted string, a literal
identifier, a translated sample). Put the marker on the same line:

```markdown
The desktop ADR uses "Record" as the section name. <!-- ste100-ignore -->
```

```kotlin
// ste100-ignore
Text("TRANSCRIPT")
```

Never add an escape hatch to hide a real violation. State the reason in the
same commit.

## §6 Staged rewrite plan (4 commits)

The rewrite is staged so no commit ships half-rewritten copy and every commit
stays reviewable. `scripts/release-gate.sh` now defaults to strict mode
(`STE100_STRICT=1`; pass `--ste100-report-only` to opt out).

| Commit | Scope | Gate state |
| --- | --- | --- |
| 1 | Governance only: this skill, `docs/RELEASE_GATE.md`, the linter, the two gate scripts, `AGENTS.md`. No existing doc or UI string is rewritten. | `--report-only` |
| 2 | Public Markdown: `README.md`, `SECURITY.md`, `CONTRIBUTING.md`, `android/README.md`. | `--report-only` |
| 3 | Kotlin UI strings: labels, error bodies, dialog copy, `contentDescription`. Add `// ste100-ignore` only where a literal must stay. | `--report-only` |
| 4 | Zero-drift sweep: fix every remaining finding, then run strict. From here the gate uses `--ste100-strict`. | `--ste100-strict` |

Commit 4 is the only commit that may flip the gate to strict. Do not flip it
early — a strict gate on an unfinished rewrite blocks every release for the
wrong reason.

## §7 What this skill does not change

- ADRs, `docs/decisions/`, and `docs/ARCHITECTURE.md` are engineering prose.
  The linter does not scan them; do not rewrite them under this skill.
- Code identifiers, type names, and CLI flags never change for copy reasons.
- Desktop copy lives in the sibling checkout `../essencia-desktop`. Cross-repo user-facing
  parity goes through `docs/DESIGN_SYNC.md` and `TASKS.md` in the same commit.

## §8 Release notes: two tiers

Release notes split into two tiers that never mix:

1. **Public "What's New" tier** — GitHub Releases, annotated tag messages
   (`git tag -a` / `-F`), and fastlane `changelogs/*.txt` (the 500-byte
   F-Droid limit). This is the energized ASD-STE100 surface: a punchy
   2–3 sentence opener, outcome-led bold bullets, zero commit SHAs, file
   paths, ADR numbers, or class names. Exclamations stay in the
   title/opener of major releases only; every §1 mechanical rule stays
   strict.
2. **Technical CHANGELOG tier** — `CHANGELOG.md` is the full contributor
   log: SHAs, ADRs, refactors, gate counts. It is exempt from the linter;
   write it for contributors, not for buyers.

Before drafting either tier, run `git log <prev-tag>..HEAD --oneline` and
check `docs/DESIGN_SYNC.md` rows dated since the prior tag — every
user-facing feature must appear in the public tier (Custom Endpoint and
Vault Key were missed once). Save tag-message drafts to
`docs/releases/vX.Y.Z-whats-new.md` and verify them mechanically before
`git tag -a`:

```sh
python3 scripts/check-ste100-docs.py --file docs/releases/vX.Y.Z-whats-new.md
```