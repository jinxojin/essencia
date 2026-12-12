# ADR-0017: For You becomes a home screen (no in-app capture)

- **Status:** Accepted (2026-12-11, maintainer direction), amended
  by ADR-0069 (dynamic due labels) and ADR-0070 (overdue/today/
  upcoming sections; EVENTS discarded; hero label removed)
- **Supersedes:** the For You feed+compose design from ADR-0013 (quick
  capture, voice row, RECENT CAPTURES on the For You tab). Capture
  itself is unchanged: every capture enters through the
  shortcut/hotkey accessibles (ADR-0012) and share intents — now the
  *only* ways in, by design. Nothing about other tabs, processing (ADR-0010/
  0011), or sync changes.

## Decision

1. **For You is a home screen with exactly three sections, in order:**
   (1) a pending-tasks hero — the count of open (upcoming + overdue,
   not completed/deleted) tasks prominently first, with an overdue
   line when any exist; (2) **EVENTS** — captured space events in a
   horizontally scrollable row of cards (time label, title, location);
   (3) **TODAY'S TASKS** — open tasks whose structured `due_at` falls
   on the local date, earliest first, completable in place. No recent
   captures feed, no prompts, no other sections. Layout language
   follows the desktop For You view / Nothing Essential Space feel
   (hero count → schedule → tasks) without copying assets or code.
2. **No in-app capture anywhere.** The note field, Capture (Execute)
   button, voice row, and recent-captures list are removed from For
   You. The shortcut/hotkey paths are not altered: Essential Key /
   volume gestures, notification actions, share-sheet text/images, and
   the default-assistant voice session still capture exactly as before.
3. **Intake moves to the scaffold.** Share-text/share-image intake,
   capture-mode (hotkey voice) handling, the voice recorder, and the
   recording timer/idle-unload effects move from `ForYouScreen` into
   the scaffold-owned `CaptureProcessor` (`rememberCaptureProcessor`
   hosts the effects; the processor owns recorder state). This also
   fixes a latent composition coupling: hotkey voice and share intake
   previously only ran while the For You tab was composed; they now
   work from any tab. While recording, the scaffold renders global
   chrome (red dot + tabular timer + Stop) under the header — that is
   app-global recording state, not a For You section.
4. **Task/event data is scaffold-loaded from the core store**
   (`list_tasks` / `list_space_events`), refreshed whenever the
   capture list refreshes (startup, processing, resume, intake), so
   counts and lists are always derived, never hardcoded. Today's-task
   derivation mirrors the desktop: structured `due_at` only (freeform
   labels never count as due today), completed tasks excluded even
   when due today. Tapping a task title opens its source capture's
   inspector when the task has one; the checkbox toggles completion
   through `set_task_status` and the hero count updates live.

## Consequences

- `home/ForYouScreen.kt` is rewritten to the three sections only;
  derivations live in `home/ForYouData.kt` (pure, JVM-tested in
  `ForYouDataTest`). `home/CaptureProcessor.kt` gains the recorder +
  intake effects; `MainActivity.kt` owns `tasks`/`events` state, the
  reload effect, the toggle handler, and the recording chrome.
- Engine pre-warm triggers follow the removed UI: warm on transport
  ready, on hotkey-voice request, and inside Process as before; the
  120 s idle unload (ADR-0011) now keys on processing/recording
  activity instead of compose-field typing.
- Living docs synced: `AGENTS.md` shell map + ADR-0011 unload wording,
  the `essencia-mobile-ui` skill §2 For You pattern.
- Verification on device surfaced a pre-existing latent bug fix folded
  in here: the processor's handle/transport lambdas captured inside
  `remember { }` froze the first-composition nulls, silently no-oping
  manual Process, the auto-process queue, and hotkey voice. They now
  read through `rememberUpdatedState`; all three paths device-verified
  working after the fix. Intake/reload catches also rethrow
  `CancellationException` instead of reporting relaunch cancellations
  as errors.
