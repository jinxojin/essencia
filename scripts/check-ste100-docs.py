#!/usr/bin/env python3
"""ASD-STE100 copy linter for Essencia public docs and Kotlin UI strings.

Stdlib only. Scans the public-facing surface described in
`.agents/skills/essencia-ste100-copy/SKILL.md` §5:

  * public Markdown docs — README.md, SECURITY.md, CONTRIBUTING.md,
    android/README.md
  * Kotlin user-facing string literals under android/app/src/main/java
  * F-Droid changelogs — fastlane/metadata/android/en-US/changelogs/*.txt
    (public copy rules plus the 500-byte F-Droid store limit)

Checks, in order:

  1. Banned synonym drift — every "Do NOT use" term in the Essencia
     Technical Dictionary (§2) that appears as a user-facing word.
  2. Sentences longer than 25 words in public Markdown prose.
  3. Passive-voice tells ("is/are/was/were/been + past participle")
     in prose and in Kotlin string literals.
  4. Trailing arrows on button labels ("Save ->", "Proceed →").
  5. Inline escape hatches that hide a violation without a reason.
  6. F-Droid changelog files over 500 bytes.

Escape hatch: put `ste100-ignore` on the same line as the finding. The
marker must carry a reason after a colon or dash, otherwise the hatch
itself is reported (rule 5).

Modes:

  --docs-only     skip the Kotlin pass (Markdown docs only)
  --file PATH     also scan PATH with the copy rules (repeatable) —
                  e.g. a release tag message draft before `git tag -a`
  --report-only   print findings, always exit 0 (pre-Commit-4 state)
  --self-test     exercise every rule offline, no repo files read
  --strict        same as default: any finding exits 1
"""

from __future__ import annotations

import argparse
import re
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]

DOCS = (
    "README.md",
    "SECURITY.md",
    "CONTRIBUTING.md",
    "android/README.md",
)

KOTLIN_ROOT = "android/app/src/main/java"

# Public F-Droid changelog texts: compressed "What's New" tier, hard-capped
# by the store at 500 bytes per file.
FASTLANE_DIR = "fastlane/metadata/android/en-US/changelogs"
MAX_FASTLANE_BYTES = 500

MAX_SENTENCE_WORDS = 25

# ---------------------------------------------------------------------------
# Rule data — mirrors the Essencia Technical Dictionary (SKILL.md §2).
# Keys are approved concepts; values are banned surface words. Matched
# case-insensitively on word boundaries, so "Record" and "records" both hit.
# ---------------------------------------------------------------------------

BANNED_SYNONYMS: dict[str, tuple[str, ...]] = {
    "capture": ("record", "entry", "artifact", "artefact"),
    "composer": ("input box", "edit box"),
    "Library": ("archive", "repository"),
    "Search": ("lookup",),
    "Collection": ("folder", "bucket"),
    "Move to Trash": ("soft delete", "purge", "wipe", "destroy", "hard delete"),
    "Restore": ("recover", "un-delete"),
    "paired device": ("buddy",),
    "sync": ("upload", "push data", "cloud sync"),
    "on-device AI": ("cloud ai", "chatgpt"),
    "Settings": ("preferences", "options menu"),
    "model pack": ("model bundle", "weights pack"),
    "Try again": ("retry later",),
    "Close": ("dismiss",),
    "Save": ("apply changes",),
    "Discard": ("abort", "drop changes"),
}

# Extra banned vocabulary from §1 rule 9 (marketing verbs).
MARKETING_WORDS = (
    "seamless",
    "seamlessly",
    "robust",
    "powerful",
    "intuitive",
    "elegant",
    "blazing",
    "magic",
    "best-in-class",
    "world-class",
    "state-of-the-art",
    "cutting-edge",
)

# Passive-voice tells: be-verb + a past participle-ish token. The check is
# deliberately conservative — it reports a candidate, and a human decides.
PASSIVE_RE = re.compile(
    r"\b(?:is|are|was|were|been|be|being)\s+"
    r"(\w+(?:ed|en)\b)\b(?!\s+by\s+\w+\s+(?:the\s+)?(?:user|reader))",
    re.IGNORECASE,
)

# Trailing arrow on a button label / short imperative line.
TRAILING_ARROW_RE = re.compile(r"(?:->|→|⇒|➜)\s*$")

# Escape hatch: `ste100-ignore` optionally followed by a reason. The reason
# must start with a letter/digit — so the Markdown comment terminator in
# `<!-- ste100-ignore -->` can never masquerade as a reason.
IGNORE_RE = re.compile(
    r"ste100-ignore\s*(?:"
    r":\s*(?P<reason_colon>[A-Za-z0-9][^<]*)"
    r"|[–—-]\s+(?P<reason_dash>[A-Za-z0-9][^<]*)"
    r")?"
)


def hatch(line: str) -> tuple[bool, bool]:
    """Return (present, has_reason) for a ste100-ignore marker on one line."""
    match = IGNORE_RE.search(line)
    if not match:
        return (False, False)
    reason = (match.group("reason_colon") or match.group("reason_dash") or "").strip()
    return (True, bool(reason))

# Markdown fences / inline code / links are not prose.
FENCE_RE = re.compile(r"^\s*(?:```|~~~)")
INLINE_CODE_RE = re.compile(r"`[^`]*`")
LINK_RE = re.compile(r"\[([^\]]*)\]\([^)]*\)")
HEADING_RE = re.compile(r"^\s{0,3}#{1,6}\s")
LIST_RE = re.compile(r"^\s*(?:[-*+]|\d+[.)])\s")
TABLE_RE = re.compile(r"^\s*\|")
QUOTE_RE = re.compile(r"^\s{0,3}>\s?")

# Kotlin user-facing literals: only these call sites carry copy.
KT_LITERAL_PATTERNS = (
    re.compile(r'Text\(\s*"((?:[^"\\]|\\.)*)"'),
    re.compile(r'contentDescription\s*=\s*"((?:[^"\\]|\\.)*)"'),
    re.compile(r'title\s*=\s*"((?:[^"\\]|\\.)*)"'),
    re.compile(r'text\s*=\s*"((?:[^"\\]|\\.)*)"'),
    re.compile(r'label\s*=\s*"((?:[^"\\]|\\.)*)"'),
)
KT_COMMENT_RE = re.compile(r"^\s*(?://|\*|/\*)")
# Interpolated strings carry runtime values — skip them.
KT_INTERPOLATED_RE = re.compile(r"\$")


class Finding:
    __slots__ = ("path", "line", "rule", "detail", "text")

    def __init__(self, path: str, line: int, rule: str, detail: str, text: str):
        self.path = path
        self.line = line
        self.rule = rule
        self.detail = detail
        self.text = text

    def render(self) -> str:
        return f"{self.path}:{self.line}: [{self.rule}] {self.detail} — {self.text.strip()[:120]}"


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------


def _split_sentences(text: str) -> list[str]:
    """Split prose into sentences on . ! ? followed by whitespace."""
    parts = re.split(r"(?<=[.!?])\s+", text)
    return [p.strip() for p in parts if p.strip()]


def _count_words(text: str) -> int:
    # Drop markdown emphasis and pipes so "**Save**" counts as one word.
    cleaned = re.sub(r"[*_`|]", " ", text)
    return len([w for w in cleaned.split() if re.search(r"[0-9A-Za-z]", w)])


def _strip_code_span(line: str) -> str:
    return INLINE_CODE_RE.sub(" ", line)


def _markdown_prose_lines(lines: list[str]):
    """Yield (line_no, prose_text) for Markdown lines that are real prose."""
    in_fence = False
    for idx, raw in enumerate(lines, start=1):
        if FENCE_RE.match(raw):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        if HEADING_RE.match(raw) or TABLE_RE.match(raw) or FENCE_RE.match(raw):
            continue
        prose = _strip_code_span(raw)
        # Links keep their label text; the URL is noise.
        prose = LINK_RE.sub(r"\1", prose)
        prose = QUOTE_RE.sub("", prose)
        prose = LIST_RE.sub("", prose)
        if prose.strip():
            yield idx, prose


def _banned_hits(text: str) -> list[tuple[str, str]]:
    """Return (banned_term, approved_term) pairs present in text."""
    hits: list[tuple[str, str]] = []
    lowered = text.lower()
    for approved, banned in BANNED_SYNONYMS.items():
        for term in banned:
            pattern = re.compile(r"(?<!\w)" + re.escape(term) + r"(?!\w)")
            if pattern.search(lowered):
                hits.append((term, approved))
    for word in MARKETING_WORDS:
        pattern = re.compile(r"(?<!\w)" + re.escape(word) + r"(?!\w)")
        if pattern.search(lowered):
            hits.append((word, "describe the observable behaviour"))
    return hits


def _kotlin_literals(line: str) -> list[str]:
    """Return user-facing string literals on one Kotlin source line."""
    literals: list[str] = []
    for pattern in KT_LITERAL_PATTERNS:
        literals.extend(m.group(1) for m in pattern.finditer(line))
    # Drop blanks and interpolated strings (they carry runtime values).
    return [v for v in literals if v.strip() and not KT_INTERPOLATED_RE.search(v)]


# ---------------------------------------------------------------------------
# Scanners
# ---------------------------------------------------------------------------


def _check_text(path: str, line_no: int, text: str) -> list[Finding]:
    """Apply every copy rule to one unit of text (prose line or UI literal).

    Returns findings for this unit only. A bare `ste100-ignore` (no reason)
    is reported once per line, never once per suppressed violation.
    """
    findings: list[Finding] = []
    has_hatch, has_reason = hatch(text)
    if has_hatch and not has_reason:
        findings.append(
            Finding(path, line_no, "bare-hatch",
                    "ste100-ignore needs a reason", text)
        )

    def report(rule: str, detail: str) -> None:
        if not has_hatch:
            findings.append(Finding(path, line_no, rule, detail, text))

    if TRAILING_ARROW_RE.search(text.strip()):
        report("arrow-label", "trailing arrow on a label")
        return findings

    for term, approved in _banned_hits(text):
        report("banned-synonym", f'"{term}" — use "{approved}"')

    for sentence in _split_sentences(text):
        words = _count_words(sentence)
        if words > MAX_SENTENCE_WORDS:
            report("long-sentence", f"{words} words (max {MAX_SENTENCE_WORDS})")

    for match in PASSIVE_RE.finditer(text):
        report("passive-voice", f'passive tell "{match.group(0).strip()}"')

    return findings


def scan_markdown(path: Path) -> list[Finding]:
    findings: list[Finding] = []
    try:
        lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError as exc:
        findings.append(Finding(str(path), 0, "unreadable", str(exc), ""))
        return findings

    for line_no, prose in _markdown_prose_lines(lines):
        # Rules run against the raw line so the hatch marker is visible, but
        # word/term checks run on the prose with code spans removed.
        findings.extend(_check_text(str(path), line_no, prose))
    return findings


def scan_kotlin(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    if not root.is_dir():
        return findings
    # One streaming pass per file (never re-read a file inside the loop).
    for path in sorted(root.rglob("*.kt")):
        rel = path.relative_to(REPO_ROOT)
        try:
            lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        for idx, raw in enumerate(lines, start=1):
            if KT_COMMENT_RE.match(raw):
                continue
            literals = _kotlin_literals(raw)
            if not literals:
                continue
            has_hatch, has_reason = hatch(raw)
            if has_hatch:
                if not has_reason:
                    findings.append(
                        Finding(str(rel), idx, "bare-hatch",
                                "ste100-ignore needs a reason", raw)
                    )
                continue
            for literal in literals:
                findings.extend(_check_text(str(rel), idx, literal))
    return findings


def scan_fastlane_file(path: Path, rel: str) -> list[Finding]:
    """One F-Droid changelog text: the 500-byte store cap plus the public
    copy rules (they are public "What's New" copy, not a technical log)."""
    findings: list[Finding] = []
    try:
        size = path.stat().st_size
    except OSError as exc:
        findings.append(Finding(rel, 0, "unreadable", str(exc), ""))
        return findings
    if size > MAX_FASTLANE_BYTES:
        findings.append(
            Finding(rel, 0, "fastlane-size",
                    f"{size} bytes (max {MAX_FASTLANE_BYTES})", "")
        )
    findings.extend(scan_markdown(path))
    return findings


def scan_fastlane(root: Path) -> list[Finding]:
    findings: list[Finding] = []
    directory = root / FASTLANE_DIR
    if not directory.is_dir():
        return findings
    for path in sorted(directory.glob("*.txt")):
        findings.extend(scan_fastlane_file(path, str(path.relative_to(root))))
    return findings


# ---------------------------------------------------------------------------
# Self-test
# ---------------------------------------------------------------------------


def self_test() -> int:
    """Exercise every rule against synthetic input. No repo files read."""
    failures: list[str] = []

    def expect(condition: bool, label: str) -> None:
        if not condition:
            failures.append(label)

    # --- sentence length -------------------------------------------------
    short = "Open Settings. Tap Save."
    long = ("This sentence keeps going and going with extra words until it "
            "finally passes the hard cap that the linter enforces on every "
            "single public document line")  # 26 words
    expect(len(_split_sentences(short)) == 2, "short splits into 2 sentences")
    expect(len(_split_sentences(long)) == 1, "long stays 1 sentence")
    expect(_count_words(long) > MAX_SENTENCE_WORDS, "long exceeds 25 words")
    expect(_count_words(short) <= MAX_SENTENCE_WORDS, "short within cap")

    # --- banned synonyms -------------------------------------------------
    hits = _banned_hits("This record is an artifact in the archive.")
    terms = {t for t, _ in hits}
    expect("record" in terms, "detects banned 'record'")
    expect("artifact" in terms, "detects banned 'artifact'")
    expect("archive" in terms, "detects banned 'archive'")
    expect(not _banned_hits("Essencia stores captures in the Library."),
           "approved vocabulary is clean")
    # Word boundaries must keep inflections out of the match.
    expect(not _banned_hits("Recording and recorded are verbs, not the noun."),
           "inflections do not false-positive")
    expect(not _banned_hits("Archived captures stay on-device."),
           "archived does not match archive")
    # A banned word inside quotes is still a finding.
    expect(bool(_banned_hits("The desktop ADR uses \"Record\" here.")),
           "quoted banned word still reports")

    # --- marketing -------------------------------------------------------
    expect(any(t == "seamless" for t, _ in _banned_hits("A seamless capture.")),
           "detects marketing verb")

    # --- passive voice ---------------------------------------------------
    expect(bool(PASSIVE_RE.search("The capture is saved by the model.")),
           "detects passive tell")
    expect(not PASSIVE_RE.search("Essencia saves the capture."),
           "active voice is clean")

    # --- trailing arrow --------------------------------------------------
    expect(bool(TRAILING_ARROW_RE.search("Save ->")), "detects ASCII arrow")
    expect(bool(TRAILING_ARROW_RE.search("Proceed →")), "detects unicode arrow")
    expect(not TRAILING_ARROW_RE.search("Save"), "plain label is clean")

    # --- escape hatch ----------------------------------------------------
    expect(hatch('Text("Record") <!-- ste100-ignore: desktop name -->') == (True, True),
           "reasoned hatch parses")
    expect(hatch("Text(\"Record\") <!-- ste100-ignore -->") == (True, False),
           "bare hatch has no reason")
    # The comment terminator must never masquerade as a reason.
    expect(hatch("Save -> <!-- ste100-ignore -->")[1] is False,
           "hatch terminator is not a reason")
    expect(hatch("No marker here") == (False, False), "absent hatch reads clean")

    # --- fastlane size rule ------------------------------------------------
    with tempfile.TemporaryDirectory(prefix="ste100-self-test-") as td:
        big = Path(td) / "big.txt"
        big.write_bytes(b"x" * (MAX_FASTLANE_BYTES + 1))
        small = Path(td) / "small.txt"
        small.write_bytes(b"x" * MAX_FASTLANE_BYTES)
        found_big = scan_fastlane_file(big, "big.txt")
        found_small = scan_fastlane_file(small, "small.txt")
        expect(any(f.rule == "fastlane-size" for f in found_big),
               "over-limit fastlane file reports fastlane-size")
        expect(not any(f.rule == "fastlane-size" for f in found_small),
               "at-limit fastlane file passes the size rule")

    # --- end-to-end on synthetic text -----------------------------------
    with tempfile.TemporaryDirectory(prefix="ste100-self-test-") as td:
        tmp = Path(td) / "ste100-self-test.md"
        tmp.write_text(
            "\n".join(
                [
                    "# Heading",
                    "",
                    # Line 3: banned term + a 26-word sentence in one line.
                    "This record is stored locally and it keeps growing far beyond "
                    "any sane limit over long runs on a device that has a small "
                    "memory pool",
                    "",
                    "Save ->",
                    "",
                    "Essencia stores captures on-device.",
                    "",
                    'Quoted "Record" is a desktop section name. '
                    "<!-- ste100-ignore: desktop section name -->",
                    "",
                    "Bare hatch hides a banned term. <!-- ste100-ignore -->",
                    "",
                ]
            ),
            encoding="utf-8",
        )
        found = scan_markdown(tmp)
        rules = {f.rule for f in found}
        expect("banned-synonym" in rules, "e2e reports banned-synonym")
        expect("long-sentence" in rules, "e2e reports long-sentence")
        expect("arrow-label" in rules, "e2e reports arrow-label")
        expect("bare-hatch" in rules, "e2e reports bare-hatch")
        # Line 9 carries a reasoned hatch: its banned term is suppressed, and the
        # bare-hatch rule fires once (line 11), never per suppressed violation.
        expect(not any(f.line == 9 for f in found), "e2e honours the reasoned hatch")
        expect(sum(1 for f in found if f.rule == "bare-hatch") == 1,
               "e2e reports bare-hatch exactly once")

    if failures:
        for label in failures:
            print(f"self-test FAIL: {label}")
        return 1
    print("ste100 self-test: all rules pass")
    return 0


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--docs-only", action="store_true",
                        help="scan public Markdown docs only")
    parser.add_argument("--file", action="append", default=[], metavar="PATH",
                        help="also scan PATH with the copy rules (repeatable); "
                             "e.g. a release tag message draft before git tag -a")
    parser.add_argument("--report-only", action="store_true",
                        help="print findings but always exit 0")
    parser.add_argument("--self-test", action="store_true",
                        help="run the offline rule self-test and exit")
    parser.add_argument("--root", default=str(REPO_ROOT),
                        help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    if args.self_test:
        return self_test()

    root = Path(args.root).resolve()
    findings: list[Finding] = []

    for rel in DOCS:
        path = root / rel
        if path.is_file():
            findings.extend(scan_markdown(path))
        else:
            print(f"ste100: missing doc {rel}", file=sys.stderr)

    findings.extend(scan_fastlane(root))

    for target in args.file:
        path = Path(target)
        if path.is_file():
            findings.extend(scan_markdown(path))
        else:
            print(f"ste100: missing --file target {target}", file=sys.stderr)
            return 2

    if not args.docs_only:
        findings.extend(scan_kotlin(root / KOTLIN_ROOT))

    for finding in findings:
        print(finding.render())

    total = len(findings)
    print(f"ste100: {total} finding(s)")

    if args.report_only:
        print("ste100: --report-only (gate not enforced)")
        return 0
    return 1 if total else 0


if __name__ == "__main__":
    raise SystemExit(main())