# ADR-0098: Mobile extraction prompt gains a writing-style block (divergence)

Status: accepted (2026-12-15, maintainer-approved after a scan of
processed captures in the desktop vault)

## Context

`SYSTEM_PROMPT` (`crates/essencia-inference/src/prompt.rs`) was
ported from desktop with identical behavioral rules, adapted only
for the model name. A scan of the 70 completed captures in the
desktop DB (`~/.local/share/essencia/essencia.db`, all
phone-processed; 51 screenshot / 10 voice / 9 note) showed the
hard mechanics working (schema, relevance gate, due preservation,
verb+object task titles, list grouping) but prose quality poor:

- 41/70 summaries in narrator voice ("User requests…", "User
  reminds me to…", "User wants to remind them…").
- 12/70 meta/process leakage ("This is not a screenshot of the
  Essencia application window…", "No specific task was extracted").
- Title == summary in 5/70; summary copies the note verbatim;
  17/70 summaries are fragments with no ending punctuation;
  12/70 titles in Title Case Every Word.
- Tags: 35/70 carry generic/meta tags (`app`, `screenshot`,
  `time`…), 9/70 carry time words, multiword tags split between
  spaces and underscores.
- Screenshot summaries are OCR inventories (every icon/clock/
  weather widget enumerated) instead of a gist.
- Whisper non-speech markers (`[Music]`, `[silence]`) were
  narrated and hallucinated ("User provided only [Music] text,
  indicating an empty screenshot") because the pipeline's
  no-speech path only triggers on an empty transcript.

Sample caveat: most screenshot/voice rows are the maintainer's
own app/lockscreen and silence/music test captures; the 9 notes
are the cleanest real-world sample and show the same narrator
voice and echo patterns.

## Decision

Mobile prompt v2 (maintainer-approved divergence from desktop):

- **All hard rules unchanged**: JSON schema, relevance gate,
  typo fixing, exact due preservation, verb+object task titles,
  multi-item list grouping.
- **New writing-style block**: never refer to "the user" or
  narrate the process; title = sentence-case phrase ≤ ~8 words,
  no ending period, never "Screenshot of…"; summary = one
  complete sentence (two max) ending with a period, adding
  information beyond the title, not copying the note verbatim;
  voice disfluencies cleaned into written sentences; tags =
  2–4 lowercase topical words (hyphenated multiwords), no time
  words and no generic/meta words.
- **Image-only**: describe gist + salient text; do not inventory
  every icon/clock/widget.
- **Non-speech rule** in the prompt, plus a deterministic
  pipeline guard: bracket-only transcripts (`[Music]` etc.)
  skip model extraction entirely and take the honest
  no-speech fallback label, transcript preserved as evidence.
- **One worked example** (note → full JSON) appended to the
  prompt: small on-device models imitate an example more
  reliably than abstract style rules, and the prompt previously
  contained zero examples.

**Amendment (v3, bench-driven, 2026-12-15):** a desktop bench
(Qwen3.5-0.8B, the 12 scan cases, seeds 42/7/123) showed v2
clean on 8/12 vs v1 0/12, with seed-stable residuals: invented
actions from garbled transcripts ("Call the user…" for
"Remind me…get open code go subscription"), reminder notes
losing their extracted tasks (medicine/sweets at every seed),
the non-speech rule over-triggering on typed identifier notes,
and title-echo summaries. v3 adds: a MUST-extract rule for
reminders/requests/errands, a second example (reminder +
list → one combined task), bracket-only wording for the
non-speech rule ("any other words, codes, or identifiers …
process its content"), an anti-invention clause, and an
explicit no-title-echo summary rule. Raw list-splitting in
model output persists but is deterministically collapsed
on-device by `collapse_repeated_list_tasks`.

## Consequences / parity

- **Divergence recorded** in `design/DESIGN_SYNC.md` (AI
  extraction contract row flipped from "Same" to a recorded
  mobile divergence). Desktop adoption is recommended —
  desktop's larger model tolerates the old prompt better, but
  the style rules are model-agnostic and the example helps any
  size — via the coordination protocol in `docs/PRINCIPLES.md`;
  until desktop adopts, phone and desktop extractions may word
  the same capture differently (fields/tasks/due semantics are
  identical, so sync merge behaviour is unaffected).
- Validation path: the bench harness (`essencia-inference`
  bench / on-device auto-bench) against the scanned captures,
  before/after. Prompt unit tests pin the new needles.
- User extra instructions (ADR-0084) still append after the
  built-in prompt, capped at 500 chars, never replacing it.

**Amendment (v4, examples removed; quant interaction, 2026-12-15):**
Cross-quant benching (35-case set, seeds 42/7/123) showed the
worked examples hijack high-fidelity quants: Q6_K/Q8_0 regurgitate
example entities/tasks (dentist/shopping) over the actual
utterance, scoring 16/35 with examples vs 24/35 without. Q4_K_M
also scores higher without them on the expanded set (21.7 vs 19.7
avg). The shipped prompt therefore drops both worked examples and
keeps only rules (style block, must-extract, bracket-only
non-speech, anti-invention). VisionPsy2-850M is the opposite
interaction (examples are its only format anchor, 15/35 with vs
6/35 without) — one more reason it is not a pack candidate.

**Amendment (v5, narrator-voice fix, 2026-12-15):** on-device
Q6_K still produced narrator summaries ("User requests…",
"Remind user…") under v4 — the negative NEVER-rule is the weakest
instruction form for small models, and the prompt's own "the
user's note" phrasing primes the token. v5 adds an abstract
positive-voice rule (imperative/first-person summaries, never
start with "User"): on the 8-case narrator-prone Q6 subset it
cut narrator summaries 4/8 → 1/8 with no entity hijack (a
concrete voice example DID hijack — sweets summary became the
dentist sentence — so the rule stays abstract). The pipeline
also gained a deterministic narrator-prefix strip
(`strip_narrator_prefix`) applied to title/summary/task titles,
catching residual cases model-independently.

**Amendment (v6, bench-driven, desktop↔mobile parity restored, 2026-12-16):**
A live 38-case strict bench on `Qwen3.5-0.8B-Q6_K` (seed 42) revealed that
v5's inline clock-time examples (`"today 14:35"` / `"tomorrow 07:00"`)
leaked verbatim onto untimed notes in 5 cases, and `"When in doubt, prefer
keep_image: false"` biased 0.8B toward discarding content images. v6
applies a surgical 3-point delta on v5: (1) removes the concrete clock
times and explicitly instructs *"if no day or time is stated, omit
`due_text`"*, (2) replaces the doubt-bias line with an explicit
`keep_image: true` branch when the note refers to or depends on the image,
and (3) adds a one-line verbatim (codes, numbers, addresses, URLs) and
same-language rule. On `Qwen3.5-0.8B-Q6_K` (seed 42), v6 improved all
metrics with zero latency cost: `24/35 → 25/35` original, `18/38 → 21/38`
strict, `13/38 → 19/38` clean-style (zero flags), and `5 → 0` clock-time
leaks. Both desktop (`src/integrations/ai/llm.rs`) and mobile
(`crates/essencia-inference/src/prompt.rs`) ship Prompt v6 in lockstep
(divergence closed in `docs/DESIGN_SYNC.md`).
