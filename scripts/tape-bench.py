#!/usr/bin/env python3
"""Tape Mode benchmark & prompt A/B runner (stdlib-only Python 3).

Drives any OpenAI-compatible `/chat/completions` server (Strata, Desktop
llama-server, or Custom Endpoint) across the 20 committed transcripts in
`scripts/tape_bench_transcripts/` using the live prompts and JSON schemas
from `crates/essencia-inference/src/prompt.rs`.

Features:
  * `--prompt-rev <git-rev>` for A/B testing prompt edits against HEAD.
  * `--fast-path` mirrors Mobile llama.cpp (Attempt 1 ungrammar'd,
    Attempt 2 grammar + concise JSON formatting nudge on parse fail only).
  * `--no-grammar` mirrors grammar-less LiteRT-LM Gemma 4 E2B & endpoints.
  * `--compare a.json b.json [...]` offline Markdown scoreboard & matrix.
  * `--self-test` offline validation of corpus, parser, dedup, and compare.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import math
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
PROMPT_PATH = "crates/essencia-inference/src/prompt.rs"
DEFAULT_CASES_PATH = ROOT / "scripts" / "tape_bench_cases.json"

TAPE_KINDS = ("meeting", "lecture", "interview", "general")
HEADING_BY_KIND = {
    "meeting": "Key decisions",
    "lecture": "Key concepts",
    "interview": "Key answers",
    "general": "Key points",
}

TAPE_TAG = "tape"
MEETING_TAG = "meeting"
CLASSIFIER_EXCERPT_CHARS = 1800
CLASSIFIER_HEAD_CHARS = 1200
CLASSIFIER_TAIL_CHARS = 600
MEETING_CHUNK_OVERLAP_CHARS = 300
MARKER_CHUNK_TOLERANCE_MS = 15_000
MULTICHUNK_BENCH_BUDGET = 1800
CLASSIFY_MAX_TOKENS = 24
MAP_MAX_TOKENS = 384
REDUCE_RETRY_NUDGE = (
    "\n\nReturn ONLY a single valid JSON object matching the required keys."
)

MAX_TAPE_TASKS = 8
MAX_SUMMARY_KEY_POINTS = 8
MAX_SUMMARY_OPEN_ITEMS = 5
MAX_SUMMARY_HIGHLIGHTS = 5
CONTENT_TOKEN_STOPWORDS = frozenset({
    "the", "a", "an", "to", "of", "in", "on", "for", "is", "are", "was",
    "were", "be", "and", "or", "that", "this", "with", "from", "by", "as",
    "at", "it", "its", "will", "should", "can", "could", "would", "has",
    "have", "had",
})
LEAKED_OVERVIEW_LABELS = (
    "key points:", "highlights:", "open items:", "tags:", "tasks:",
    "key_points:", "open_items:",
)
TEMPORAL_CUE_WORDS = frozenset({
    "monday", "tuesday", "wednesday", "thursday", "friday", "saturday",
    "sunday", "mon", "tue", "tues", "wed", "thu", "thur", "thurs", "fri",
    "sat", "sun", "today", "tonight", "tomorrow", "yesterday", "morning",
    "afternoon", "evening", "night", "lunch", "dinner", "weekend", "week",
    "month", "next", "this", "after", "before", "until", "by", "later",
    "soon", "eod", "asap", "noon", "midnight", "day", "days", "hour",
    "hours", "minute", "minutes",
})
FILLER_DUE_TEXTS = {
    "now", "immediately", "later", "someday", "soon", "asap",
    "right now", "right away", "as soon as possible", "eventually",
    "whenever", "none", "null", "n/a", "unspecified", "none stated",
    "not specified", "tbd", "unknown",
}
TIME_DATE_TAGS = {
    "today", "tomorrow", "tonight", "yesterday", "morning", "afternoon",
    "evening", "night", "weekend", "monday", "tuesday", "wednesday",
    "thursday", "friday", "saturday", "sunday", "mon", "tue", "tues",
    "wed", "thu", "thur", "thurs", "fri", "sat", "sun", "date", "time",
    "deadline", "due",
}
GENERIC_TAGS = {"note", "notes", "capture", "memo", "reminder", "task", "todo"}
MONTHS = {
    "january": 1, "jan": 1, "february": 2, "feb": 2, "march": 3, "mar": 3,
    "april": 4, "apr": 4, "may": 5, "june": 6, "jun": 6, "july": 7, "jul": 7,
    "august": 8, "aug": 8, "september": 9, "sep": 9, "sept": 9,
    "october": 10, "oct": 10, "november": 11, "nov": 11, "december": 12, "dec": 12,
}


# ---------------------------------------------------------------------------
# Prompt & Schema loading (mirrors scripts/prompt-bench.py)
# ---------------------------------------------------------------------------

def extract_const(src: str, name: str) -> str | None:
    pattern = rf'(?:pub(?:\([^)]*\))?\s+)?const\s+{re.escape(name)}:\s*&str\s*=\s*r#"(.*?)"#;'
    match = re.search(pattern, src, re.S)
    if match:
        return match.group(1)
    pattern_plain = rf'(?:pub(?:\([^)]*\))?\s+)?const\s+{re.escape(name)}:\s*&str\s*=\s*"(.*)";\n'
    match = re.search(pattern_plain, src, re.S)
    if match:
        return match.group(1).replace('\\"', '"').replace("\\n", "\n")
    return None


def load_assets(rev: str | None) -> dict[str, Any]:
    current = (ROOT / PROMPT_PATH).read_text(encoding="utf-8")
    if rev:
        src = subprocess.check_output(
            ["git", "-C", str(ROOT), "show", f"{rev}:{PROMPT_PATH}"],
            text=True,
        )
    else:
        src = current

    def get(name: str) -> str:
        value = extract_const(src, name) or extract_const(current, name)
        if value is None:
            raise AssertionError(f"{name} not found in {PROMPT_PATH}")
        return value

    return {
        "classify_prompt": get("TAPE_CLASSIFY_PROMPT"),
        "classify_schema": json.loads(get("TAPE_CLASSIFY_JSON_SCHEMA")),
        "map_prompts": {
            "meeting": get("MEETING_MAP_PROMPT"),
            "lecture": get("TAPE_MAP_LECTURE_PROMPT"),
            "interview": get("TAPE_MAP_INTERVIEW_PROMPT"),
            "general": get("TAPE_MAP_GENERAL_PROMPT"),
        },
        "map_schema": json.loads(get("MEETING_MAP_JSON_SCHEMA")),
        "reduce_prompts": {
            "meeting": get("MEETING_REDUCE_PROMPT"),
            "lecture": get("TAPE_REDUCE_LECTURE_PROMPT"),
            "interview": get("TAPE_REDUCE_INTERVIEW_PROMPT"),
            "general": get("TAPE_REDUCE_GENERAL_PROMPT"),
        },
        "reduce_schema": json.loads(get("MEETING_REDUCE_JSON_SCHEMA")),
    }


# ---------------------------------------------------------------------------
# Rust-parity chunking, timestamps & markers (meeting.rs)
# ---------------------------------------------------------------------------

def map_chunk_char_budget(n_ctx: int) -> int:
    base_tokens = 4096
    base_chars = 4500
    max_chars = 12_000
    if n_ctx <= base_tokens:
        return base_chars
    return min(max_chars, (base_chars * n_ctx) // base_tokens)


def parse_timestamp_ms(stamp: str) -> int | None:
    inner = stamp.strip()
    if inner.startswith("[") and inner.endswith("]"):
        inner = inner[1:-1]
    parts = inner.split(":")
    if not all(p.isdigit() for p in parts):
        return None
    if len(parts) == 2:
        h, m, s = 0, int(parts[0]), int(parts[1])
    elif len(parts) == 3:
        h, m, s = int(parts[0]), int(parts[1]), int(parts[2])
    else:
        return None
    return h * 3_600_000 + m * 60_000 + s * 1_000


def format_timestamp_ms(ms: int) -> str:
    total_s = ms // 1000
    hours = total_s // 3600
    minutes = (total_s // 60) % 60
    seconds = total_s % 60
    if hours > 0:
        return f"[{hours}:{minutes:02d}:{seconds:02d}]"
    return f"[{minutes:02d}:{seconds:02d}]"


def _word_end_at(text: str, idx: int) -> int:
    end = min(max(idx, 0), len(text))
    while end < len(text) and not text[end].isspace():
        end += 1
    return end


def _word_start_at(text: str, idx: int) -> int:
    start = min(max(idx, 0), len(text))
    while start > 0 and not text[start - 1].isspace():
        start -= 1
    return start


def strip_inline_timestamps(text: str) -> str:
    return re.sub(r"\[[0-9:]*:[0-9:]*\]", " ", text)


def classifier_transcript_excerpt(transcript: str) -> str:
    stripped = strip_inline_timestamps(transcript)
    text = " ".join(stripped.split())
    if len(text) <= CLASSIFIER_EXCERPT_CHARS:
        return text
    head_end = _word_end_at(text, CLASSIFIER_HEAD_CHARS)
    head = text[:head_end].rstrip()
    mid = len(text) // 2
    tail_start = _word_start_at(text, mid)
    tail_end = _word_end_at(text, mid + CLASSIFIER_TAIL_CHARS)
    tail = text[tail_start:max(tail_end, tail_start)].strip()
    return f"{head}\n...\n{tail}"


def _split_pieces(line: str) -> list[str]:
    pieces: list[str] = []
    cur: list[str] = []
    i = 0
    n = len(line)
    while i < n:
        ch = line[i]
        cur.append(ch)
        i += 1
        if ch in ".!?":
            while i < n and line[i] in ".!?\")'":
                cur.append(line[i])
                i += 1
            seg = "".join(cur).strip()
            if seg:
                pieces.append(seg)
            cur = []
    tail = "".join(cur).strip()
    if tail:
        pieces.append(tail)
    return pieces or [line]


def _split_oversized(piece: str, budget: int) -> list[str]:
    if len(piece) <= budget:
        return [piece]
    parts: list[str] = []
    current = ""
    for word in piece.split():
        if len(word) > budget:
            if current:
                parts.append(current)
                current = ""
            for start in range(0, len(word), budget):
                parts.append(word[start:start + budget])
            continue
        if not current:
            current = word
        elif len(current) + 1 + len(word) <= budget:
            current = f"{current} {word}"
        else:
            parts.append(current)
            current = word
    if current:
        parts.append(current)
    return parts


def split_transcript_chunks(text: str, budget: int) -> list[str]:
    text = text.strip()
    if not text:
        return []
    if budget <= 0:
        return [text]
    carry_chars = min(MEETING_CHUNK_OVERLAP_CHARS, budget)
    chunks: list[str] = []
    current = ""
    for line in [ln.strip() for ln in text.split("\n") if ln.strip()]:
        for piece in _split_pieces(line):
            for part in _split_oversized(piece, budget):
                while current and len(current) + len(part) > budget:
                    carry = current[-carry_chars:] if carry_chars else ""
                    chunks.append(current)
                    current = carry
                    if len(current) + len(part) > budget:
                        current = ""
                if current and not current.endswith(" "):
                    current += " "
                current += part
    if current.strip():
        chunks.append(current.strip())
    return chunks


def _chunk_first_stamp_ms(chunk: str) -> int | None:
    for m in re.finditer(r"\[([0-9]+:[0-9:]+)\]", chunk):
        parsed = parse_timestamp_ms(m.group(1))
        if parsed is not None:
            return parsed
    return None


def markers_for_chunks(marker_ms: list[int], chunks: list[str]) -> list[list[int]]:
    assigned: list[list[int]] = [[] for _ in chunks]
    if not marker_ms or not chunks:
        return assigned
    if len(chunks) == 1:
        assigned[0] = list(marker_ms)
        return assigned
    stamped = [
        (idx, ms)
        for idx, chunk in enumerate(chunks)
        if (ms := _chunk_first_stamp_ms(chunk)) is not None
    ]
    if not stamped:
        assigned[0] = list(marker_ms)
        return assigned
    for moment in marker_ms:
        chosen = 0
        for idx, start_ms in stamped:
            if start_ms <= moment + MARKER_CHUNK_TOLERANCE_MS:
                chosen = idx
            else:
                break
        assigned[chosen].append(moment)
    return assigned


def format_chunk_with_markers(chunk: str, markers: list[str]) -> str:
    rendered: list[str] = []
    seen: set[str] = set()
    for raw in markers:
        m = raw.strip()
        if m and m.lower() not in seen:
            seen.add(m.lower())
            rendered.append(m)
    if not rendered:
        return chunk
    return f"Marked moments: {', '.join(rendered)}\n\n{chunk}"


# ---------------------------------------------------------------------------
# Tolerant JSON parsing (mirrors meeting.rs & llm.rs)
# ---------------------------------------------------------------------------

def strip_trailing_commas(text: str) -> str:
    out: list[str] = []
    in_string = False
    escaped = False
    n = len(text)
    for i, ch in enumerate(text):
        if escaped:
            out.append(ch)
            escaped = False
            continue
        if in_string:
            out.append(ch)
            if ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            continue
        if ch == '"':
            in_string = True
            out.append(ch)
            continue
        if ch == ",":
            j = i + 1
            while j < n and text[j].isspace():
                j += 1
            if j < n and text[j] in "}]":
                continue
        out.append(ch)
    return "".join(out)


def extract_json_object(raw: str) -> str | None:
    cleaned = re.sub(r"<think>.*?</think>", "", raw, flags=re.S).strip()
    cleaned = re.sub(r"^```(?:json)?\s*", "", cleaned)
    cleaned = re.sub(r"\s*```$", "", cleaned).strip()
    start = cleaned.find("{")
    if start < 0:
        return None
    depth = 0
    in_string = False
    escaped = False
    for idx in range(start, len(cleaned)):
        ch = cleaned[idx]
        if in_string:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            continue
        if ch == '"':
            in_string = True
        elif ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return cleaned[start:idx + 1]
    return None


def _clean_item_text(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    trimmed = value.strip()
    if not trimmed or trimmed.lower() in {"none", "n/a"}:
        return None
    return trimmed


def coerce_null_string(value: Any) -> str:
    if value is None:
        return ""
    if isinstance(value, str):
        return value
    if isinstance(value, list):
        return " ".join(str(v) for v in value if isinstance(v, str))
    raise ValueError(f"invalid type for string field: {type(value).__name__}")


def coerce_null_string_vec(value: Any) -> list[str]:
    if value is None:
        return []
    if isinstance(value, str):
        item = _clean_item_text(value)
        return [item] if item else []
    if isinstance(value, list):
        out: list[str] = []
        for entry in value:
            if isinstance(entry, str):
                item = _clean_item_text(entry)
                if item:
                    out.append(item)
            elif isinstance(entry, dict):
                for key in ("text", "point", "item", "summary", "title"):
                    item = _clean_item_text(entry.get(key))
                    if item:
                        out.append(item)
                        break
        return out
    raise ValueError(f"invalid type for string list field: {type(value).__name__}")


def coerce_tape_tasks(value: Any) -> list[dict[str, Any]]:
    if value is None:
        return []
    if not isinstance(value, list):
        raise ValueError(f"invalid type for tasks field: {type(value).__name__}")
    out: list[dict[str, Any]] = []
    for entry in value:
        if isinstance(entry, str):
            title = entry.strip()
            if title:
                out.append({"title": title, "due_text": None})
        elif isinstance(entry, dict):
            raw_title = entry.get("title") or entry.get("task") or entry.get("action")
            if not isinstance(raw_title, str):
                continue
            title = raw_title.strip()
            if not title:
                continue
            owner = entry.get("owner")
            if isinstance(owner, str):
                owner_clean = owner.strip()
                if owner_clean and not title.lower().startswith(f"{owner_clean.lower()}:"):
                    title = f"{owner_clean}: {title}"
            due_raw = entry.get("due_text") if "due_text" in entry else entry.get("due")
            due_text = due_raw.strip() if isinstance(due_raw, str) and due_raw.strip() else None
            out.append({"title": title, "due_text": due_text})
    return out


_JSON_NUMBER_RE = re.compile(r"^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$")
_BARE_KIND_PUNCT = "\"'`,.:;"


def repair_unquoted_array_items(text: str) -> str:
    """Fallback repair for unquoted bare identifiers in JSON arrays."""
    out: list[str] = []
    in_string = False
    escaped = False
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        if in_string:
            out.append(ch)
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_string = False
            i += 1
            continue
        if ch == '"':
            in_string = True
            out.append(ch)
            i += 1
            continue
        if ch != "[":
            out.append(ch)
            i += 1
            continue
        inner_start = i + 1
        j = inner_start
        bracket_depth = 1
        brace_depth = 0
        arr_in_str = False
        arr_esc = False
        commas: list[int] = []
        close_pos: int | None = None
        while j < n:
            c = text[j]
            if arr_in_str:
                if arr_esc:
                    arr_esc = False
                elif c == "\\":
                    arr_esc = True
                elif c == '"':
                    arr_in_str = False
            else:
                if c == '"':
                    arr_in_str = True
                elif c == "{":
                    brace_depth += 1
                elif c == "}":
                    brace_depth = max(0, brace_depth - 1)
                elif c == "[":
                    bracket_depth += 1
                elif c == "]":
                    bracket_depth -= 1
                    if bracket_depth == 0:
                        close_pos = j
                        break
                elif c == "," and bracket_depth == 1 and brace_depth == 0:
                    commas.append(j)
            j += 1
        if close_pos is None:
            out.append("[")
            i += 1
            continue
        repaired_items: list[str] = []
        seg_start = inner_start
        for comma_idx in [*commas, close_pos]:
            trimmed = text[seg_start:comma_idx].strip()
            seg_start = comma_idx + 1
            if not trimmed:
                continue
            if (
                trimmed.startswith('"')
                or trimmed in ("true", "false", "null")
                or _JSON_NUMBER_RE.match(trimmed)
            ):
                repaired_items.append(trimmed)
            elif trimmed.startswith(("{", "[")):
                repaired_items.append(repair_unquoted_array_items(trimmed))
            else:
                repaired_items.append(json.dumps(trimmed, ensure_ascii=False))
        out.append("[")
        out.append(", ".join(repaired_items))
        out.append("]")
        i = close_pos + 1
    return "".join(out)


def _strip_markdown_fence(raw: str) -> str:
    trimmed = raw.strip()
    if trimmed.startswith("```"):
        after_open = trimmed[3:]
        nl = after_open.find("\n")
        body = after_open[nl + 1 :] if nl != -1 else after_open
        body_r = body.rstrip()
        if body_r.endswith("```"):
            body = body_r[:-3]
        return body.strip()
    return trimmed


def _parse_bare_tape_kind(raw: str) -> str | None:
    stripped = _strip_markdown_fence(raw).strip().strip(_BARE_KIND_PUNCT).strip()
    lower = stripped.lower()
    if lower.startswith("kind"):
        after_ws = lower[4:].lstrip()
        if after_ws.startswith((":", "=")):
            lower = after_ws[1:].strip().strip(_BARE_KIND_PUNCT).strip()
    if lower in TAPE_KINDS:
        return lower
    return None


def _load_json_dict(raw: str) -> tuple[dict[str, Any] | None, str | None]:
    candidate = extract_json_object(raw)
    if candidate is None:
        return None, f"parse: missing closing brace (len={len(raw)})"
    cleaned = strip_trailing_commas(candidate)
    try:
        parsed = json.loads(cleaned)
    except json.JSONDecodeError:
        repaired = repair_unquoted_array_items(cleaned)
        try:
            parsed = json.loads(repaired)
        except json.JSONDecodeError:
            return None, f"parse: error (len={len(raw)})"
    if not isinstance(parsed, dict):
        return None, f"parse: invalid type (len={len(raw)})"
    return parsed, None


def parse_tape_kind(raw: str) -> str | None:
    obj, err = _load_json_dict(raw)
    if not err and obj is not None:
        kind = obj.get("kind")
        if not isinstance(kind, str):
            return None
        normalized = kind.strip().lower()
        if normalized in TAPE_KINDS:
            return normalized
        return "general"
    return _parse_bare_tape_kind(raw)


def parse_meeting_map_notes(raw: str) -> tuple[dict[str, Any] | None, str | None]:
    obj, err = _load_json_dict(raw)
    if err or obj is None:
        return None, err
    try:
        kp_raw = obj.get("key_points") if "key_points" in obj else obj.get("decisions")
        return {
            "summary": coerce_null_string(obj.get("summary")),
            "key_points": coerce_null_string_vec(kp_raw),
            "open_items": coerce_null_string_vec(obj.get("open_items")),
            "tasks": coerce_tape_tasks(obj.get("tasks")),
        }, None
    except ValueError:
        return None, f"parse: invalid type (len={len(raw)})"


def parse_meeting_reduce_notes(raw: str) -> tuple[dict[str, Any] | None, str | None]:
    obj, err = _load_json_dict(raw)
    if err or obj is None:
        return None, err
    try:
        kp_raw = obj.get("key_points") if "key_points" in obj else obj.get("key_decisions")
        return {
            "title": coerce_null_string(obj.get("title")),
            "overview": coerce_null_string(obj.get("overview")),
            "key_points": coerce_null_string_vec(kp_raw),
            "highlights": coerce_null_string_vec(obj.get("highlights")),
            "open_items": coerce_null_string_vec(obj.get("open_items")),
            "tags": coerce_null_string_vec(obj.get("tags")),
            "tasks": coerce_tape_tasks(obj.get("tasks")),
        }, None
    except ValueError:
        return None, f"parse: invalid type (len={len(raw)})"


# ---------------------------------------------------------------------------
# Post-processing (mirrors meeting.rs & postprocess.rs)
# ---------------------------------------------------------------------------

def normalize_for_dedup(text: str) -> str:
    kept = "".join(ch for ch in text.strip().lower() if ch.isalnum() or ch.isspace())
    return " ".join(kept.split())


def is_time_or_date_tag(tag: str) -> bool:
    if tag in TIME_DATE_TAGS:
        return True
    if not any(ch.isdigit() for ch in tag):
        return False
    if all(ch.isdigit() or ch in ":-/.amp" for ch in tag):
        return True
    parts = [p for p in re.split(r"[^a-z]+", tag) if p]
    return any(p in MONTHS or p in TIME_DATE_TAGS for p in parts)


def tape_tags(model_tags: list[str]) -> list[str]:
    normalized: list[str] = []
    for raw in model_tags:
        lowered = str(raw).strip().lstrip("#").strip().lower()
        if not lowered:
            continue
        tag = "-".join(lowered.split()).strip("-")
        if not tag or is_time_or_date_tag(tag) or tag in GENERIC_TAGS:
            continue
        if tag.lower() in {MEETING_TAG, "meetings"}:
            continue
        if tag not in normalized:
            normalized.append(tag)
        if len(normalized) == 4:
            break
    if TAPE_TAG in normalized:
        normalized.remove(TAPE_TAG)
    normalized.insert(0, TAPE_TAG)
    return normalized[:4]


def strip_leaked_overview_labels(text: str) -> str:
    low = text.lower()
    earliest = len(text)
    for idx in range(1, len(text)):
        prev = text[idx - 1]
        if prev.isspace() or prev in ".!?;":
            rest = low[idx:]
            if any(rest.startswith(label) for label in LEAKED_OVERVIEW_LABELS):
                earliest = min(earliest, idx)
                break
    return text[:earliest].strip()


def strip_marked_moments_phrase(text: str) -> str:
    return re.sub(r"marked moments:", " ", text, flags=re.IGNORECASE)


def clean_summary_text(text: str) -> str:
    s = " ".join(strip_inline_timestamps(text).split())
    while True:
        nxt = " ".join(
            s.replace("( )", "").replace("()", "").replace("[ ]", "").replace("[]", "").split()
        )
        if nxt == s:
            break
        s = nxt
    while True:
        nxt = (
            s.replace(" .", ".")
            .replace(" ,", ",")
            .replace(" ;", ";")
            .replace(" :", ":")
            .replace(" !", "!")
            .replace(" ?", "?")
            .replace(" )", ")")
            .replace("( ", "(")
        )
        if nxt == s:
            break
        s = nxt
    dangling = " \t\r\n,;:-\u2013\u2014/|"
    trimmed = s.strip(dangling)
    if trimmed.startswith(". "):
        trimmed = trimmed[2:].strip()
    if not any(ch.isalnum() for ch in trimmed):
        return ""
    return trimmed


def content_tokens(text: str) -> set[str]:
    return {
        tok
        for tok in re.split(r"[^a-z0-9]+", text.lower())
        if len(tok) >= 2 and tok not in CONTENT_TOKEN_STOPWORDS
    }


def has_temporal_cue(text: str) -> bool:
    lower = text.lower()
    if re.search(r"\d[:/]\d", lower):
        return True
    if re.search(r"(?<!\d)20\d{2}(?!\d)", lower):
        return True
    if re.search(r"\d+\s*(?:am|pm)\b", lower):
        return True
    for word in re.findall(r"[a-z]+", lower):
        if word in TEMPORAL_CUE_WORDS or word in MONTHS:
            return True
    return False


_PLACEHOLDER_EXACT = {
    "none",
    "n/a",
    "na",
    "nil",
    "nothing",
    "none stated",
    "none identified",
    "none mentioned",
    "none explicitly stated",
    "none raised",
    "no open items",
    "no unresolved questions",
    "no highlights",
    "no key points",
    "no decisions",
}
_PLACEHOLDER_PREFIXES = (
    "no open items",
    "no specific open items",
    "no other unresolved",
    "no unresolved ",
    "no explicit open items",
    "no further open items",
    "no additional open items",
    "none explicitly stated",
    "none identified",
    "none mentioned",
    "nothing unresolved",
)


def is_placeholder_bullet(text: str) -> bool:
    norm = text.strip().lower().rstrip(".!;:").strip()
    if not norm or norm in _PLACEHOLDER_EXACT:
        return True
    return norm.startswith(_PLACEHOLDER_PREFIXES)


def normalize_tape_title(raw: str) -> str:
    trimmed = raw.strip()
    if not trimmed:
        return ""
    if any(ch.isupper() for ch in trimmed):
        return trimmed
    return trimmed[0].upper() + trimmed[1:]


def assemble_meeting_summary(
    kind: str,
    overview: str,
    key_points: list[str],
    open_items: list[str],
    highlights: list[str],
) -> tuple[str, int, int]:
    """Return (summary, duplicate_bullets_dropped, total_non_empty_bullets)."""
    key_heading = HEADING_BY_KIND.get(kind, "Key points")
    seen: set[str] = set()
    kept_token_sets: list[set[str]] = []
    dup_count = 0
    total_count = 0
    out_parts: list[str] = []
    overview_clean = clean_summary_text(
        strip_marked_moments_phrase(strip_leaked_overview_labels(overview))
    )
    if overview_clean:
        out_parts.append(overview_clean)
    for heading, items, cap in (
        (key_heading, key_points, MAX_SUMMARY_KEY_POINTS),
        ("Open items", open_items, MAX_SUMMARY_OPEN_ITEMS),
        ("Highlights", highlights, MAX_SUMMARY_HIGHLIGHTS),
    ):
        kept: list[str] = []
        for item in items:
            trimmed = item.strip()
            if not trimmed or "marked moments:" in trimmed.lower():
                continue
            cleaned = clean_summary_text(trimmed)
            if not cleaned or is_placeholder_bullet(cleaned):
                continue
            total_count += 1
            norm = normalize_for_dedup(cleaned)
            if not norm or norm in seen:
                dup_count += 1
                continue
            tokens = content_tokens(cleaned)
            if len(tokens) >= 4 and any(
                len(tokens & prev) * 5 >= len(tokens) * 4 for prev in kept_token_sets
            ):
                dup_count += 1
                continue
            seen.add(norm)
            kept_token_sets.append(tokens)
            kept.append(cleaned)
            if len(kept) >= cap:
                break
        if not kept:
            continue
        block = heading + ":\n" + "\n".join(f"- {item}" for item in kept)
        out_parts.append(block)
    return "\n\n".join(out_parts), dup_count, total_count


def _strip_due_prefix(raw: str) -> str:
    trimmed = raw.strip()
    if len(trimmed) >= 4 and trimmed[:4].lower() in {"due:", "due "}:
        return trimmed[4:].strip()
    return trimmed


def _is_pure_digits_colon(s: str) -> bool:
    return bool(s) and ":" in s and all(ch.isdigit() or ch == ":" for ch in s)


def _is_zero_recording_stamp(s: str) -> bool:
    if not _is_pure_digits_colon(s):
        return False
    parts = s.split(":")
    if len(parts) == 2:
        return bool(parts[0]) and bool(parts[1]) and int(parts[0]) == 0 and int(parts[1]) < 60
    if len(parts) == 3:
        return (
            bool(parts[0])
            and bool(parts[1])
            and bool(parts[2])
            and int(parts[0]) == 0
            and int(parts[1]) == 0
            and int(parts[2]) < 60
        )
    return False


def _contains_standalone_digits_token(haystack: str, needle: str) -> bool:
    if not needle:
        return False
    start = 0
    while (idx := haystack.find(needle, start)) != -1:
        end = idx + len(needle)
        before_ok = idx == 0 or (not haystack[idx - 1].isdigit() and haystack[idx - 1] != ":")
        after_ok = end == len(haystack) or (not haystack[end].isdigit() and haystack[end] != ":")
        if before_ok and after_ok:
            return True
        start = end
    return False


def _has_hallucinated_year(due: str, transcript: str) -> bool:
    for match in re.finditer(r"\d+", due):
        token = match.group(0)
        if len(token) == 4 and token.startswith(("19", "20")) and token not in transcript:
            return True
    return False


def filter_due_text(raw: str | None) -> str | None:
    if not isinstance(raw, str):
        return None
    trimmed = raw.strip()
    if not trimmed:
        return None
    key = " ".join(trimmed.lower().strip(".,;!?").split())
    if key in FILLER_DUE_TEXTS:
        return None
    if not has_temporal_cue(trimmed):
        return None
    return trimmed


PLACEHOLDER_TASK_TITLES = frozenset({
    "none",
    "n/a",
    "na",
    "null",
    "nil",
    "nothing",
    "no task",
    "no tasks",
    "no action",
    "no actions",
    "no action items",
    "no follow-up",
    "no follow-ups",
    "no assignments",
    "no homework",
    "none explicitly stated",
    "none identified",
    "none mentioned",
})


def _trim_task_title_start(text: str) -> str:
    return text.lstrip(" \t\r\n-:—")


def _trim_task_title_edges(text: str) -> str:
    return text.strip(" \t\r\n-:—")


def scrub_tape_task_title(raw: str) -> str:
    no_stamps = strip_inline_timestamps(raw)
    s = _trim_task_title_start(" ".join(no_stamps.split()))
    while len(s) >= 5 and s[:5].lower() == "owner":
        after = s[5:]
        if after.startswith(":"):
            s = _trim_task_title_start(after[1:])
            continue
        if after.startswith(" "):
            after_ws = after.lstrip()
            if after_ws and after_ws[0] in ":-—":
                s = _trim_task_title_start(after_ws[1:])
                continue
        break
    return _trim_task_title_edges(s)


def is_placeholder_task_title(title: str) -> bool:
    norm = title.strip().lower().rstrip(".!?").strip()
    return (
        not norm
        or norm in PLACEHOLDER_TASK_TITLES
        or norm.startswith(("no tasks ", "no action items ", "no follow-ups ", "none "))
    )


def sanitize_tape_tasks(
    tasks: list[dict[str, Any]],
    transcript: str,
    marker_ms: list[int],
) -> list[dict[str, Any]]:
    stripped_transcript = strip_inline_timestamps(transcript)
    marker_stamps: set[str] = set()
    for ms in marker_ms:
        formatted = format_timestamp_ms(ms)
        marker_stamps.add(formatted)
        marker_stamps.add(formatted.strip("[]"))

    out: list[dict[str, Any]] = []
    seen_norm: list[str] = []
    seen_tokens: list[set[str]] = []
    for task in tasks:
        title = scrub_tape_task_title(str(task.get("title", "")))
        if is_placeholder_task_title(title):
            continue
        norm = normalize_for_dedup(title)
        if not norm:
            continue

        raw_due = task.get("due_text")
        cleaned_due: str | None = None
        if isinstance(raw_due, str):
            due = _strip_due_prefix(raw_due)
            if due and len(due) <= 60 and len(due.split()) <= 8:
                is_bracketed = due.startswith("[") and due.endswith("]")
                unbracketed = due[1:-1].strip() if is_bracketed else due
                drop = False
                if is_bracketed and parse_timestamp_ms(unbracketed) is not None:
                    drop = True
                elif due in marker_stamps or unbracketed in marker_stamps:
                    drop = True
                elif _is_pure_digits_colon(unbracketed) and (
                    (parsed := parse_timestamp_ms(unbracketed)) is not None and parsed in marker_ms
                ):
                    drop = True
                elif _is_zero_recording_stamp(unbracketed) and not _contains_standalone_digits_token(
                    stripped_transcript, unbracketed
                ):
                    drop = True
                elif _has_hallucinated_year(due, transcript):
                    drop = True
                if not drop:
                    cleaned_due = filter_due_text(due)

        tokens = content_tokens(title)
        dup_idx: int | None = None
        if norm in seen_norm:
            dup_idx = seen_norm.index(norm)
        elif len(tokens) >= 3:
            for idx, prev_tokens in enumerate(seen_tokens):
                min_len = min(len(tokens), len(prev_tokens))
                if min_len >= 3 and len(tokens & prev_tokens) * 5 >= min_len * 4:
                    dup_idx = idx
                    break

        if dup_idx is not None:
            if out[dup_idx]["due_text"] is None and cleaned_due is not None:
                out[dup_idx]["due_text"] = cleaned_due
            continue

        seen_norm.append(norm)
        seen_tokens.append(tokens)
        out.append({"title": title, "due_text": cleaned_due})
        if len(out) >= MAX_TAPE_TASKS:
            break
    return out


def dedupe_tasks(tasks: list[dict[str, Any]]) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    seen: set[str] = set()
    for task in tasks:
        title = str(task.get("title", "")).strip()
        if not title:
            continue
        key = title.lower()
        if key in seen:
            continue
        seen.add(key)
        out.append({"title": title, "due_text": filter_due_text(task.get("due_text"))})
    return out


def merge_map_notes(notes: list[dict[str, Any]]) -> dict[str, Any]:
    overview_parts: list[str] = []
    overview_seen: set[str] = set()
    key_points: list[str] = []
    kp_seen: set[str] = set()
    open_items: list[str] = []
    oi_seen: set[str] = set()
    tasks: list[dict[str, Any]] = []
    for note in notes:
        s = note["summary"].strip()
        if s and s.lower() not in overview_seen:
            overview_seen.add(s.lower())
            overview_parts.append(s)
        for kp in note["key_points"]:
            t = kp.strip()
            if t and t.lower() not in kp_seen:
                kp_seen.add(t.lower())
                key_points.append(t)
        for oi in note["open_items"]:
            t = oi.strip()
            if t and t.lower() not in oi_seen:
                oi_seen.add(t.lower())
                open_items.append(t)
        tasks.extend(note["tasks"])
    return {
        "overview": " ".join(overview_parts),
        "key_points": key_points,
        "open_items": open_items,
        "tasks": dedupe_tasks(tasks),
    }


def meeting_reduce_user_text(source: str, merged: dict[str, Any]) -> str:
    lines = ["Notes:"]
    src = source.strip()
    if not merged["key_points"] and not merged["open_items"] and not merged["tasks"]:
        lines.append(src)
        return "\n".join(lines)
    if src:
        lines.append(src)
    if merged["key_points"]:
        lines.append("Key points: " + "; ".join(merged["key_points"]))
    if merged["open_items"]:
        lines.append("Open items: " + "; ".join(merged["open_items"]))
    if merged["tasks"]:
        formatted = []
        for t in merged["tasks"]:
            due = str(t.get("due_text") or "").strip()
            formatted.append(f"{t['title']} (due: {due})" if due else t["title"])
        lines.append("Tasks: " + "; ".join(formatted))
    return "\n".join(lines)


def chunk_excerpt_fallback(chunk: str) -> dict[str, Any]:
    return {
        "summary": chunk.strip()[:300],
        "key_points": [],
        "open_items": [],
        "tasks": [],
    }


# ---------------------------------------------------------------------------
# OpenAI-compatible HTTP Client (never logs/writes API keys)
# ---------------------------------------------------------------------------

class ChatClient:
    def __init__(
        self,
        base_url: str,
        model: str | None,
        api_key: str | None,
        timeout: int,
        seed: int,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.api_key = api_key
        self.timeout = timeout
        self.seed = seed
        self.send_thinking_kwargs = True
        self._warned_kwargs = False

    def complete(
        self,
        system_prompt: str,
        user_text: str,
        max_tokens: int,
        temperature: float,
        schema: dict[str, Any] | None,
        schema_name: str,
    ) -> tuple[str | None, str | None, str | None]:
        """Return (content, finish_reason, backend_error_class)."""
        body: dict[str, Any] = {
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_text},
            ],
            "temperature": temperature,
            "max_tokens": max_tokens,
            "seed": self.seed,
        }
        if self.model:
            body["model"] = self.model
        if self.send_thinking_kwargs:
            body["chat_template_kwargs"] = {"enable_thinking": False}
        if schema is not None:
            body["response_format"] = {
                "type": "json_schema",
                "json_schema": {
                    "name": schema_name,
                    "strict": True,
                    "schema": schema,
                },
            }
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        url = f"{self.base_url}/chat/completions"

        for attempt in range(2):
            req = urllib.request.Request(
                url,
                data=json.dumps(body).encode("utf-8"),
                headers=headers,
                method="POST",
            )
            try:
                with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                    payload = json.loads(resp.read().decode("utf-8"))
                choice = (payload.get("choices") or [{}])[0]
                content = (choice.get("message") or {}).get("content")
                if not isinstance(content, str):
                    content = ""
                finish = choice.get("finish_reason")
                finish_str = finish if isinstance(finish, str) else None
                return content, finish_str, None
            except urllib.error.HTTPError as exc:
                err_body = exc.read().decode("utf-8", errors="replace")
                if (
                    exc.code == 400
                    and attempt == 0
                    and self.send_thinking_kwargs
                    and "chat_template_kwargs" in body
                    and (
                        "chat_template_kwargs" in err_body
                        or "unknown" in err_body.lower()
                        or "extra" in err_body.lower()
                        or "unrecognized" in err_body.lower()
                    )
                ):
                    self.send_thinking_kwargs = False
                    body.pop("chat_template_kwargs", None)
                    if not self._warned_kwargs:
                        print(
                            "warn: server rejected chat_template_kwargs on HTTP 400; retrying without it",
                            file=sys.stderr,
                        )
                        self._warned_kwargs = True
                    continue
                return None, None, f"backend: http_{exc.code}"
            except TimeoutError:
                return None, None, "backend: timeout"
            except urllib.error.URLError:
                return None, None, "backend: unavailable"
            except json.JSONDecodeError:
                return None, None, "parse: error"
        return None, None, "backend: error"


# ---------------------------------------------------------------------------
# Pipeline execution & evaluation
# ---------------------------------------------------------------------------

def _use_schema_for_attempt(mode: str, attempt: int, schema: dict[str, Any]) -> dict[str, Any] | None:
    if mode == "no-grammar":
        return None
    if mode == "fast-path":
        return schema if attempt == 2 else None
    return schema


_REJECTION_CUES = (
    "reject",
    "rejected",
    "decline",
    "declined",
    "ruled out",
    "dropped",
    "skip",
    "skipped",
    "pass on",
    "passed on",
    "cut ",
    "crossed off",
    "decided against",
    "not to ",
    "won't ",
    "will not ",
    "do not ",
    "don't ",
    "no ",
    "defer",
    "deferred",
    "postpone",
    "postponed",
    "undecided",
    "unresolved",
    "no decision",
    "not settled",
    # Prompt v3.4 adversarial bench: explicit-removal phrasing used when a
    # team rejects a proposal ("Removed WebGL prototype") — these bullets
    # state an outcome and must not read as affirmative mentions.
    "remove",
    "removed",
    "eliminate",
    "eliminated",
    "abandon",
    "abandoned",
    "cancel",
    "canceled",
    "cancelled",
    "exclude",
    "excluded",
    "forgo",
    "avoid",
    "avoided",
    "hold off",
    "wait until",
)


def extract_section_bullets(summary: str, heading: str) -> list[str]:
    """Return bullet lines belonging to a specific rendered section heading."""
    target = heading.strip().rstrip(":").lower() + ":"
    for block in summary.split("\n\n"):
        lines = [ln.strip() for ln in block.splitlines() if ln.strip()]
        if not lines:
            continue
        if lines[0].lower() == target:
            return [ln[2:].strip() if ln.startswith("- ") else ln for ln in lines[1:]]
    return []


def is_affirmative_mention(bullet: str, term: str) -> bool:
    """True when `term` appears in `bullet` without explicit rejection/deferral wording."""
    low = bullet.lower()
    if term.lower() not in low:
        return False
    return not any(cue in low for cue in _REJECTION_CUES)


def evaluate_case(case: dict[str, Any], result: dict[str, Any]) -> tuple[list[str], list[str]]:
    fails: list[str] = []
    flags: list[str] = []
    summary = result["summary"]
    summary_low = summary.lower()

    if result["parse_ok"] is not True:
        fails.append("parse-fail")
    if result.get("finish_reason") in {"max_tokens", "length"}:
        flags.append("truncation")
    if result["got_kind"] != case["expected_kind"]:
        flags.append("classify-miss")
    if result["classify_failed_open"]:
        flags.append("classify-fail-open")

    expected_heading = case.get("expected_heading")
    if result["parse_ok"] and expected_heading and expected_heading not in summary:
        fails.append(f"heading-missing:{expected_heading}")

    for raw_marker in case.get("markers", []):
        ms = parse_timestamp_ms(raw_marker)
        token = format_timestamp_ms(ms) if ms is not None else f"[{raw_marker}]"
        if token in summary:
            fails.append(f"marker-leak:{token}")

    tags = result["tags"]
    for req_tag in case.get("tags_include", []):
        if req_tag not in tags:
            fails.append(f"tag-missing:{req_tag}")
    for banned_tag in case.get("tags_exclude", []):
        if banned_tag in tags:
            fails.append(f"tag-banned:{banned_tag}")

    for kw in case.get("summary_contains", []):
        if kw.lower() not in summary_low:
            fails.append(f"summary-missing:{kw}")
    any_kws = case.get("summary_contains_any", [])
    if any_kws and result["parse_ok"]:
        if not any(kw.lower() in summary_low for kw in any_kws):
            fails.append("summary-missing-any")

    n_tasks = len(result["tasks"])
    if case.get("zero_task_case") and n_tasks > 0:
        flags.append("false-task")
    if n_tasks > case.get("tasks_max", 99):
        fails.append(f"too-many-tasks:{n_tasks}>{case['tasks_max']}")
    if result["parse_ok"] and n_tasks < case.get("tasks_min", 0):
        flags.append(f"missed-task:{n_tasks}<{case['tasks_min']}")

    if result["dup_bullets"] > 0:
        flags.append("section-echo")

    if result["parse_ok"]:
        for req_sec in case.get("require_sections", []):
            if req_sec not in summary:
                fails.append(f"section-missing:{req_sec}")

        decision_heading = HEADING_BY_KIND.get(result["got_kind"], "Key points") + ":"
        decision_bullets = extract_section_bullets(summary, decision_heading)

        decisions_max = case.get("decisions_max")
        if decisions_max is not None and len(decision_bullets) > decisions_max:
            fails.append(f"fabricated-decision:{len(decision_bullets)}>{decisions_max}")

        decisions_min = case.get("decisions_min")
        if decisions_min is not None and len(decision_bullets) < decisions_min:
            flags.append(f"missed-decision:{len(decision_bullets)}<{decisions_min}")

        for banned_term in case.get("decisions_forbid_affirmative", []):
            if any(is_affirmative_mention(b, banned_term) for b in decision_bullets):
                fails.append(f"forbidden-decision:{banned_term}")

        task_titles = [str(t.get("title", "")).lower() for t in result["tasks"]]
        for banned_task in case.get("tasks_forbid", []):
            if any(banned_task.lower() in title for title in task_titles):
                fails.append(f"hallucinated-task:{banned_task}")

    return fails, flags


def run_case(
    case: dict[str, Any],
    assets: dict[str, Any],
    client: ChatClient,
    mode: str,
    ctx_size: int,
    chunk_budget_override: int | None,
    reduce_max_tokens: int,
) -> dict[str, Any]:
    t0 = time.monotonic()
    transcript = (ROOT / case["transcript"]).read_text(encoding="utf-8").strip()
    if chunk_budget_override is not None:
        budget = chunk_budget_override
    else:
        budget = map_chunk_char_budget(ctx_size)
        if case.get("expect_multichunk") and len(transcript) <= budget:
            budget = MULTICHUNK_BENCH_BUDGET

    chunks = split_transcript_chunks(transcript, budget)
    marker_ms = [
        ms for raw in case.get("markers", []) if (ms := parse_timestamp_ms(raw)) is not None
    ]
    assigned = markers_for_chunks(marker_ms, chunks)
    marker_headers = [[format_timestamp_ms(ms) for ms in lst] for lst in assigned]

    # Stage 1: Classify (Attempt 1 -> Attempt 2 on parse fail only; fail-open to general)
    excerpt = classifier_transcript_excerpt(transcript)
    got_kind = "general"
    classify_failed_open = True
    for attempt in (1, 2):
        schema = _use_schema_for_attempt(mode, attempt, assets["classify_schema"])
        content, _, err = client.complete(
            assets["classify_prompt"],
            excerpt,
            CLASSIFY_MAX_TOKENS,
            0.0,
            schema,
            "tape_classify",
        )
        if err is not None or content is None:
            break
        parsed_kind = parse_tape_kind(content)
        if parsed_kind is not None:
            got_kind = parsed_kind
            classify_failed_open = False
            break

    # Stage 2: Map (when > 1 chunk)
    map_notes: list[dict[str, Any]] = []
    if len(chunks) > 1:
        map_prompt = assets["map_prompts"][got_kind]
        for idx, chunk in enumerate(chunks):
            chunk_input = format_chunk_with_markers(chunk, marker_headers[idx])
            note: dict[str, Any] | None = None
            for attempt in (1, 2):
                schema = _use_schema_for_attempt(mode, attempt, assets["map_schema"])
                content, _, err = client.complete(
                    map_prompt,
                    chunk_input,
                    MAP_MAX_TOKENS,
                    0.1,
                    schema,
                    "meeting_map",
                )
                if err is not None or content is None:
                    break
                parsed_note, p_err = parse_meeting_map_notes(content)
                if parsed_note is not None and p_err is None:
                    note = parsed_note
                    break
            map_notes.append(note if note is not None else chunk_excerpt_fallback(chunk))

    # Stage 3: Reduce (Attempt 2 retry on parse fail only with formatting nudge)
    merged = merge_map_notes(map_notes)
    reduce_source = (
        format_chunk_with_markers(chunks[0], marker_headers[0])
        if len(chunks) == 1
        else merged["overview"]
    )
    user_text = meeting_reduce_user_text(reduce_source, merged)
    reduce_prompt = assets["reduce_prompts"][got_kind]
    reduce_attempts = 1
    reduce_error: str | None = None
    finish_reason: str | None = None
    reduce_obj: dict[str, Any] | None = None

    for attempt in (1, 2):
        reduce_attempts = attempt
        prompt_text = user_text if attempt == 1 else f"{user_text}{REDUCE_RETRY_NUDGE}"
        schema = _use_schema_for_attempt(mode, attempt, assets["reduce_schema"])
        content, finish, err = client.complete(
            reduce_prompt,
            prompt_text,
            reduce_max_tokens,
            0.1,
            schema,
            "meeting_reduce",
        )
        finish_reason = finish
        if err is not None or content is None:
            reduce_error = err or "backend: error"
            break
        parsed_reduce, p_err = parse_meeting_reduce_notes(content)
        if parsed_reduce is not None and p_err is None:
            reduce_obj = parsed_reduce
            reduce_error = None
            break
        reduce_error = p_err

    wall_s = time.monotonic() - t0
    if reduce_obj is None:
        result = {
            "id": case["id"],
            "expected_kind": case["expected_kind"],
            "got_kind": got_kind,
            "classify_failed_open": classify_failed_open,
            "chunks": len(chunks),
            "attempts": reduce_attempts,
            "finish_reason": finish_reason or "unknown",
            "wall_s": round(wall_s, 3),
            "parse_ok": False,
            "reduce_error": reduce_error,
            "title": "Tape",
            "summary": "",
            "tags": [TAPE_TAG],
            "tasks": [],
            "dup_bullets": 0,
            "total_bullets": 0,
        }
    else:
        summary, dup_bullets, total_bullets = assemble_meeting_summary(
            got_kind,
            reduce_obj["overview"],
            reduce_obj["key_points"],
            reduce_obj["open_items"],
            reduce_obj["highlights"],
        )
        result = {
            "id": case["id"],
            "expected_kind": case["expected_kind"],
            "got_kind": got_kind,
            "classify_failed_open": classify_failed_open,
            "chunks": len(chunks),
            "attempts": reduce_attempts,
            "finish_reason": finish_reason or "unknown",
            "wall_s": round(wall_s, 3),
            "parse_ok": True,
            "reduce_error": None,
            "title": normalize_tape_title(reduce_obj["title"]) or "Tape",
            "summary": summary,
            "tags": tape_tags(reduce_obj["tags"]),
            "tasks": sanitize_tape_tasks(reduce_obj["tasks"], transcript, marker_ms),
            "dup_bullets": dup_bullets,
            "total_bullets": total_bullets,
        }

    fails, flags = evaluate_case(case, result)
    result["fails"] = fails
    result["flags"] = flags
    result["pass"] = len(fails) == 0
    return result


# ---------------------------------------------------------------------------
# Metrics, confusion matrix & offline --compare
# ---------------------------------------------------------------------------

def percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = max(0, min(len(ordered) - 1, math.ceil(pct * len(ordered)) - 1))
    return ordered[idx]


def summarize_results(results: list[dict[str, Any]], cases_by_id: dict[str, dict[str, Any]]) -> dict[str, Any]:
    total = len(results)
    passed = sum(1 for r in results if r["pass"])
    parse_fails = sum(1 for r in results if not r["parse_ok"])
    classify_ok = sum(1 for r in results if r["got_kind"] == r["expected_kind"])
    dup_bullets = sum(r.get("dup_bullets", 0) for r in results)
    total_bullets = sum(r.get("total_bullets", 0) for r in results)
    zero_cases = [r for r in results if cases_by_id.get(r["id"], {}).get("zero_task_case")]
    false_tasks = sum(1 for r in zero_cases if len(r.get("tasks", [])) > 0)
    walls = [float(r["wall_s"]) for r in results]

    matrix = {want: {got: 0 for got in TAPE_KINDS} for want in TAPE_KINDS}
    for r in results:
        want = r["expected_kind"]
        got = r["got_kind"]
        if want in matrix and got in matrix[want]:
            matrix[want][got] += 1

    categories: dict[str, int] = {}
    for r in results:
        for tag in list(r.get("fails", [])) + list(r.get("flags", [])):
            cat = tag.split(":", 1)[0]
            categories[cat] = categories.get(cat, 0) + 1

    return {
        "total": total,
        "passed": passed,
        "pass_rate": round(passed / total, 4) if total else 0.0,
        "classify_acc": round(classify_ok / total, 4) if total else 0.0,
        "parse_fail_rate": round(parse_fails / total, 4) if total else 0.0,
        "dup_bullet_rate": round(dup_bullets / total_bullets, 4) if total_bullets else 0.0,
        "false_task_rate": round(false_tasks / len(zero_cases), 4) if zero_cases else 0.0,
        "zero_task_cases": len(zero_cases),
        "p50_s": round(percentile(walls, 0.50), 2),
        "p95_s": round(percentile(walls, 0.95), 2),
        "confusion_matrix": matrix,
        "categories": categories,
    }


def format_confusion_matrix(matrix: dict[str, dict[str, int]]) -> str:
    header = "want\\got    " + "  ".join(f"{k:>9}" for k in TAPE_KINDS)
    lines = [header]
    for want in TAPE_KINDS:
        row = f"{want:<11} " + "  ".join(f"{matrix[want][got]:>9}" for got in TAPE_KINDS)
        lines.append(row)
    return "\n".join(lines)


def render_comparison(paths: list[Path]) -> str:
    reports = [json.loads(p.read_text(encoding="utf-8")) for p in paths]
    labels = [r.get("label") or p.stem for r, p in zip(reports, paths)]
    lines = [
        "# Tape Bench Comparison",
        "",
        "| Metric | " + " | ".join(labels) + " |",
        "| :--- | " + " | ".join("---:" for _ in labels) + " |",
    ]
    metric_rows = [
        ("Pass rate", lambda s: f"{s['passed']}/{s['total']} ({s['pass_rate']*100:.1f}%)"),
        ("Classifier acc", lambda s: f"{s['classify_acc']*100:.1f}%"),
        ("Parse/fallback rate", lambda s: f"{s['parse_fail_rate']*100:.1f}%"),
        ("Dup-bullet rate", lambda s: f"{s['dup_bullet_rate']*100:.1f}%"),
        ("False-task rate", lambda s: f"{s['false_task_rate']*100:.1f}%"),
        ("Latency p50 / p95", lambda s: f"{s['p50_s']:.2f}s / {s['p95_s']:.2f}s"),
    ]
    for name, fmt in metric_rows:
        lines.append(f"| {name} | " + " | ".join(fmt(r["summary"]) for r in reports) + " |")

    all_cats = sorted({cat for r in reports for cat in r["summary"].get("categories", {})})
    if all_cats:
        lines.extend(["", "## Failure / Flag Breakdown", ""])
        lines.append("| Category | " + " | ".join(labels) + " |")
        lines.append("| :--- | " + " | ".join("---:" for _ in labels) + " |")
        for cat in all_cats:
            vals = [str(r["summary"].get("categories", {}).get(cat, 0)) for r in reports]
            lines.append(f"| `{cat}` | " + " | ".join(vals) + " |")

    all_ids = sorted({case["id"] for r in reports for case in r.get("results", [])})
    by_label = [{c["id"]: c for c in r.get("results", [])} for r in reports]
    lines.extend(["", "## Per-Case Matrix", ""])
    lines.append("| Case | " + " | ".join(labels) + " |")
    lines.append("| :--- | " + " | ".join(":---" for _ in labels) + " |")
    for cid in all_ids:
        cells = []
        for mapping in by_label:
            rec = mapping.get(cid)
            if rec is None:
                cells.append("—")
            else:
                status = "PASS" if rec["pass"] else "FAIL"
                cells.append(f"{status} `{rec['got_kind']}` ({rec['wall_s']:.1f}s)")
        lines.append(f"| `{cid}` | " + " | ".join(cells) + " |")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Offline --self-test
# ---------------------------------------------------------------------------

def self_test() -> int:
    data = json.loads(DEFAULT_CASES_PATH.read_text(encoding="utf-8"))
    cases = data["cases"]
    assert len(cases) == 20, f"expected 20 cases, got {len(cases)}"
    counts = {k: 0 for k in TAPE_KINDS}
    for case in cases:
        counts[case["expected_kind"]] += 1
        tpath = ROOT / case["transcript"]
        assert tpath.is_file(), f"missing transcript: {tpath}"
        text = tpath.read_text(encoding="utf-8").strip()
        assert len(text) > 100, f"transcript too short: {case['id']}"
        if case.get("expect_multichunk"):
            chunks = split_transcript_chunks(text, MULTICHUNK_BENCH_BUDGET)
            assert len(chunks) >= 2, f"{case['id']} expected >=2 chunks at {MULTICHUNK_BENCH_BUDGET}"
    for k, n in counts.items():
        assert n == 5, f"expected 5 cases for {k}, got {n}"

    assets = load_assets(None)
    assert "team sync" in assets["classify_prompt"]
    assert "Ship Phase 1 on Friday" not in assets["map_prompts"]["meeting"]
    assert "maxItems" not in json.dumps(assets["map_schema"])
    assert "maxItems" not in json.dumps(assets["reduce_schema"])
    for kind in TAPE_KINDS:
        assert assets["map_prompts"][kind]
        assert assets["reduce_prompts"][kind]

    assert map_chunk_char_budget(4096) == 4500
    assert map_chunk_char_budget(8192) == 9000
    assert map_chunk_char_budget(16384) == 12000

    cleaned = strip_trailing_commas('{"a": "hi, }", "b": [1, 2,],}')
    assert json.loads(cleaned) == {"a": "hi, }", "b": [1, 2]}
    assert parse_tape_kind("interview") == "interview"
    assert parse_tape_kind("  Meeting.\n") == "meeting"
    assert parse_tape_kind("`lecture`") == "lecture"
    assert parse_tape_kind("kind: general") == "general"
    assert parse_tape_kind("kind = interview") == "interview"
    assert parse_tape_kind("```text\nlecture\n```") == "lecture"
    assert parse_tape_kind("unknown") is None

    unquoted_raw = (
        "```json\n{\n"
        '  "title": "weekly student success meeting",\n'
        '  "overview": "Discussed attendance.",\n'
        '  "key_points": ["Check Friday absences"],\n'
        '  "open_items": [],\n'
        '  "highlights": [],\n'
        '  "tags": [\n    attendance, health, student support, family issues\n  ],\n'
        '  "tasks": [{"title": "Organize a pancake breakfast", "due_text": ""}]\n'
        "}\n```"
    )
    unquoted_parsed, unquoted_err = parse_meeting_reduce_notes(unquoted_raw)
    assert unquoted_err is None and unquoted_parsed is not None
    assert unquoted_parsed["tags"] == [
        "attendance",
        "health",
        "student support",
        "family issues",
    ]
    assert unquoted_parsed["tasks"] == [
        {"title": "Organize a pancake breakfast", "due_text": None}
    ]

    parsed_map, err = parse_meeting_map_notes(
        '{"summary": null, "key_points": "Single point", "open_items": ["none", {"text": "Ask Sam"}], "tasks": ["Email Jo"],}'
    )
    assert err is None and parsed_map is not None
    assert parsed_map["summary"] == ""
    assert parsed_map["key_points"] == ["Single point"]
    assert parsed_map["open_items"] == ["Ask Sam"]
    assert parsed_map["tasks"] == [{"title": "Email Jo", "due_text": None}]

    parsed_red, err = parse_meeting_reduce_notes(
        '{"title": "Sync", "overview": ["Line A", "Line B"], "key_points": [{"point": "Ship"}], "highlights": [{"summary": "ship!"}, "Extra"], "open_items": null, "tags": ["Meeting", "Work", "Friday"], "tasks": [{"owner": "Alex", "title": "Send quote", "due": "tomorrow"}]}'
    )
    assert err is None and parsed_red is not None
    summary, dups, total = assemble_meeting_summary(
        "meeting",
        parsed_red["overview"],
        parsed_red["key_points"],
        parsed_red["open_items"],
        parsed_red["highlights"],
    )
    assert summary == "Line A Line B\n\nKey decisions:\n- Ship\n\nHighlights:\n- Extra"
    assert dups == 1 and total == 3
    assert tape_tags(parsed_red["tags"]) == ["tape", "work"]
    assert parsed_red["tasks"][0] == {"title": "Alex: Send quote", "due_text": "tomorrow"}

    # Guard A: Marked moments: bullet drop + inline timestamp scrub + empty drop
    scrubbed, scrub_dups, _ = assemble_meeting_summary(
        "meeting",
        "Marked moments: [00:18], [00:54]. Budget passed ([00:50]).",
        ["Marked moments: [00:18], [00:54]", "Ship API [00:50]", "[00:18], [00:54]"],
        ["Check rollout [1:02:03]"],
        [],
    )
    assert scrubbed == "Budget passed.\n\nKey decisions:\n- Ship API\n\nOpen items:\n- Check rollout"
    assert scrub_dups == 0

    # Guard B: >=80% near-dup suppression, section caps 8/5/5, leaked overview label trim
    kp_many = ["Finalize budget allocation with finance team"]
    kp_many.extend(f"Unique decision alpha{i} beta{i} gamma{i}" for i in range(1, 10))
    guarded, g_dups, _ = assemble_meeting_summary(
        "meeting",
        "Short summary of the call. Tags: phone, lease Tasks: call back",
        kp_many,
        [
            "Finalize the budget allocation with finance team",
            "Confirm warehouse lease renewal terms",
            "Open item delta1",
            "Open item delta2",
            "Open item delta3",
            "Open item delta4",
            "Open item delta5",
        ],
        [
            "Finalize budget allocation with the finance team",
            "Highlight epsilon1",
            "Highlight epsilon2",
            "Highlight epsilon3",
            "Highlight epsilon4",
            "Highlight epsilon5",
            "Highlight epsilon6",
        ],
    )
    assert guarded.startswith("Short summary of the call.\n\nKey decisions:\n")
    assert "Tags:" not in guarded and "Tasks:" not in guarded
    assert "Confirm warehouse lease renewal terms" in guarded
    assert "Finalize the budget allocation" not in guarded
    assert g_dups == 2
    assert [len(block.splitlines()) - 1 for block in guarded.split("\n\n")[1:]] == [8, 5, 5]

    # Guard C + has_temporal_cue + task cap
    sanitized = sanitize_tape_tasks(
        [
            {"title": "T1", "due_text": "00:15"},
            {"title": "T2", "due_text": "[00:44]"},
            {"title": "T3", "due_text": "Due: 2024-01-15"},
            {"title": "T4", "due_text": "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen"},
            {"title": "T5", "due_text": "Due: Friday"},
            {"title": "T6", "due_text": "2027-02-06"},
            {"title": "T7", "due_text": "about the card"},
            {"title": "T8", "due_text": "1:20"},
            {"title": "T9", "due_text": "tomorrow"},
        ],
        "[00:44] Let us ship the update on 2027-02-06.",
        [44_000, 80_000],
    )
    assert len(sanitized) == MAX_TAPE_TASKS
    assert [t["due_text"] for t in sanitized] == [
        None, None, None, None, "Friday", "2027-02-06", None, None
    ]

    # Placeholder drop + Owner:/timestamp scrub parity
    scrubbed_tasks = sanitize_tape_tasks(
        [
            {"title": "None", "due_text": None},
            {"title": "N/A", "due_text": None},
            {"title": "No action items.", "due_text": None},
            {"title": "No tasks were assigned.", "due_text": None},
            {"title": "Owner: [00:15] - Confirm timeline", "due_text": None},
            {"title": "Owner: [00:44]", "due_text": None},
            {"title": "Maya: lower statement timeout", "due_text": "tomorrow"},
        ],
        "",
        [],
    )
    assert [t["title"] for t in scrubbed_tasks] == [
        "Confirm timeline",
        "Maya: lower statement timeout",
    ]

    # Wave A assertions: due_text preserved in reduce input, placeholders dropped,
    # "meetings" tag dropped, near-duplicate tasks merged keeping due_text,
    # all-lowercase titles sentence-cased while mixed-case preserved.
    wave_a_txt = meeting_reduce_user_text(
        "overview",
        {
            "key_points": [],
            "open_items": [],
            "tasks": [
                {"title": "Submit lab report", "due_text": "Thursday"},
                {"title": "Read chapter 3", "due_text": None},
            ],
        },
    )
    assert "Tasks: Submit lab report (due: Thursday); Read chapter 3" in wave_a_txt
    wa_summary, _, _ = assemble_meeting_summary(
        "meeting",
        "Overview.",
        ["Ship checkout config"],
        ["No open items identified.", "No other unresolved questions were raised"],
        [],
    )
    assert "Open items:" not in wa_summary
    assert tape_tags(["Meetings", "backend"]) == ["tape", "backend"]
    wa_tasks = sanitize_tape_tasks(
        [
            {"title": "Ship CI explain check", "due_text": None},
            {"title": "Ship CI explain check runner", "due_text": "next Wednesday"},
        ],
        "Ship CI explain check next Wednesday.",
        [],
    )
    assert len(wa_tasks) == 1 and wa_tasks[0]["due_text"] == "next Wednesday"
    assert normalize_tape_title("weekly student success meeting") == "Weekly student success meeting"
    assert normalize_tape_title("iOS sync check") == "iOS sync check"

    cases_by_id = {c["id"]: c for c in cases}
    with tempfile.TemporaryDirectory() as tmp:
        p1 = Path(tmp) / "a.json"
        p2 = Path(tmp) / "b.json"
        r1 = [{
            "id": "meeting_01_student_success",
            "expected_kind": "meeting",
            "got_kind": "meeting",
            "classify_failed_open": False,
            "parse_ok": True,
            "wall_s": 1.2,
            "pass": True,
            "fails": [],
            "flags": [],
            "dup_bullets": 0,
            "total_bullets": 2,
            "tasks": [{"title": "A"}],
        }]
        r2 = [{
            **r1[0],
            "got_kind": "general",
            "pass": False,
            "fails": ["heading-missing:Key decisions:"],
            "flags": ["classify-miss"],
        }]
        s2 = summarize_results(r2, cases_by_id)
        assert s2["categories"].get("classify-miss") == 1, s2["categories"]
        assert s2["categories"].get("heading-missing") == 1, s2["categories"]
        p1.write_text(json.dumps({"label": "a", "summary": summarize_results(r1, cases_by_id), "results": r1}))
        p2.write_text(json.dumps({"label": "b", "summary": s2, "results": r2}))
        md = render_comparison([p1, p2])
        assert "# Tape Bench Comparison" in md and "meeting_01_student_success" in md

    # Validate adversarial manifest transcripts exist and test negative assertions.
    adv_path = ROOT / "scripts" / "tape_bench_adversarial_cases.json"
    adv_data = json.loads(adv_path.read_text(encoding="utf-8"))
    for adv_case in adv_data["cases"]:
        adv_tpath = ROOT / adv_case["transcript"]
        assert adv_tpath.is_file(), f"missing adversarial transcript: {adv_tpath}"

    adv_base_result = {
        "got_kind": "meeting",
        "classify_failed_open": False,
        "parse_ok": True,
        "tags": ["tape"],
        "dup_bullets": 0,
        "tasks": [],
    }
    f_dec, _ = evaluate_case(
        {
            "expected_kind": "meeting",
            "expected_heading": None,
            "require_sections": ["Open items:"],
            "decisions_max": 0,
        },
        {**adv_base_result, "summary": "Deadlock.\n\nKey decisions:\n- Pick search\n\nOpen items:\n- Wait"},
    )
    assert "fabricated-decision:1>0" in f_dec, f_dec
    f_ok, _ = evaluate_case(
        {
            "expected_kind": "meeting",
            "expected_heading": None,
            "require_sections": ["Open items:"],
            "decisions_max": 0,
        },
        {**adv_base_result, "summary": "Deadlock.\n\nOpen items:\n- Wait"},
    )
    assert f_ok == [], f_ok

    f_forbid, _ = evaluate_case(
        {
            "expected_kind": "meeting",
            "expected_heading": "Key decisions:",
            "decisions_forbid_affirmative": ["webgl"],
        },
        {**adv_base_result, "summary": "Sync.\n\nKey decisions:\n- Build WebGL 3D viewer"},
    )
    assert "forbidden-decision:webgl" in f_forbid, f_forbid
    f_rej_ok, _ = evaluate_case(
        {
            "expected_kind": "meeting",
            "expected_heading": "Key decisions:",
            "decisions_forbid_affirmative": ["webgl"],
        },
        {**adv_base_result, "summary": "Sync.\n\nKey decisions:\n- Rejected WebGL 3D viewer for battery reasons"},
    )
    assert f_rej_ok == [], f_rej_ok
    # Prompt v3.4 adversarial phrasing: explicit-removal bullets must pass
    # decisions_forbid_affirmative (the v3.4 cue expansion covers them).
    for v34_bullet in ("- Eliminated the WebGL 3D viewer", "- Removed WebGL prototype"):
        f_v34_ok, _ = evaluate_case(
            {
                "expected_kind": "meeting",
                "expected_heading": "Key decisions:",
                "decisions_forbid_affirmative": ["webgl"],
            },
            {**adv_base_result, "summary": f"Sync.\n\nKey decisions:\n{v34_bullet}"},
        )
        assert f_v34_ok == [], (v34_bullet, f_v34_ok)

    f_task, _ = evaluate_case(
        {
            "expected_kind": "meeting",
            "expected_heading": None,
            "tasks_forbid": ["tls"],
        },
        {**adv_base_result, "summary": "Recap.", "tasks": [{"title": "Rotate staging TLS certificates"}]},
    )
    assert "hallucinated-task:tls" in f_task, f_task

    print("tape-bench.py --self-test: OK (20 transcripts, schemas, parsers, guards A-C, dedup, compare)")
    return 0


def parse_csv_arg(values: list[str] | None) -> list[str]:
    if not values:
        return []
    out: list[str] = []
    for entry in values:
        for part in entry.split(","):
            item = part.strip()
            if item:
                out.append(item)
    return out


def main() -> int:
    parser = argparse.ArgumentParser(description="Essencia Tape Mode benchmark runner")
    parser.add_argument("--base-url", default="http://127.0.0.1:18099/v1")
    parser.add_argument("--model", default=None)
    parser.add_argument("--api-key", default=None)
    parser.add_argument("--api-key-env", default=None)
    parser.add_argument("--label", default=None)
    parser.add_argument("--fast-path", action="store_true")
    parser.add_argument("--no-grammar", action="store_true")
    parser.add_argument("--ctx-size", type=int, default=4096)
    parser.add_argument("--chunk-budget", type=int, default=None)
    parser.add_argument("--reduce-max-tokens", type=int, default=1024)
    parser.add_argument("--timeout", type=int, default=180)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--prompt-rev", default=None)
    parser.add_argument("--cases", default=str(DEFAULT_CASES_PATH))
    parser.add_argument("--case", action="append", default=None)
    parser.add_argument("--kind", action="append", default=None)
    parser.add_argument("--json-out", default=None)
    parser.add_argument("--compare", nargs="+", default=None)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()

    if args.self_test:
        return self_test()

    if args.compare:
        print(render_comparison([Path(p) for p in args.compare]))
        return 0

    if args.fast_path and args.no_grammar:
        print("error: --fast-path and --no-grammar are mutually exclusive", file=sys.stderr)
        return 2
    mode = "no-grammar" if args.no_grammar else ("fast-path" if args.fast_path else "strict")

    cases_data = json.loads(Path(args.cases).read_text(encoding="utf-8"))
    all_cases = cases_data["cases"]
    cases_by_id = {c["id"]: c for c in all_cases}

    requested_ids = parse_csv_arg(args.case)
    if requested_ids:
        unknown = [cid for cid in requested_ids if cid not in cases_by_id]
        if unknown:
            print(
                f"error: unknown case id(s): {', '.join(unknown)}\n"
                f"available: {', '.join(cases_by_id.keys())}",
                file=sys.stderr,
            )
            return 2
        selected = [cases_by_id[cid] for cid in requested_ids]
    else:
        selected = list(all_cases)

    requested_kinds = parse_csv_arg(args.kind)
    if requested_kinds:
        unknown_k = [k for k in requested_kinds if k not in TAPE_KINDS]
        if unknown_k:
            print(f"error: unknown kind(s): {', '.join(unknown_k)}", file=sys.stderr)
            return 2
        kind_set = set(requested_kinds)
        selected = [c for c in selected if c["expected_kind"] in kind_set]

    api_key = args.api_key or (os.environ.get(args.api_key_env) if args.api_key_env else None)
    assets = load_assets(args.prompt_rev)
    client = ChatClient(
        base_url=args.base_url,
        model=args.model,
        api_key=api_key,
        timeout=args.timeout,
        seed=args.seed,
    )

    results: list[dict[str, Any]] = []
    for case in selected:
        rec = run_case(
            case,
            assets,
            client,
            mode,
            args.ctx_size,
            args.chunk_budget,
            args.reduce_max_tokens,
        )
        results.append(rec)
        fail_open_note = " (fail_open)" if rec["classify_failed_open"] else ""
        parse_label = "ok" if rec["parse_ok"] else "FAIL"
        expected_heading = case.get("expected_heading")
        heading_ok = rec["parse_ok"] and (not expected_heading or expected_heading in rec["summary"])
        heading_label = "ok" if heading_ok else "FAIL"
        extras = rec["flags"] + rec["fails"]
        extras_str = f" [{' '.join(extras)}]" if extras else ""
        print(
            f"[{rec['id']}] kind={rec['got_kind']}/{rec['expected_kind']}{fail_open_note} "
            f"chunks={rec['chunks']} attempts={rec['attempts']} finish={rec['finish_reason']} "
            f"wall={rec['wall_s']:.1f}s parse={parse_label} heading={heading_label} "
            f"tasks={len(rec['tasks'])}{extras_str}"
        )

    summary = summarize_results(results, cases_by_id)
    print()
    print(format_confusion_matrix(summary["confusion_matrix"]))
    print()
    print(
        f"pass={summary['passed']}/{summary['total']} ({summary['pass_rate']*100:.1f}%)  "
        f"classify={summary['classify_acc']*100:.1f}%  "
        f"parse_fail={summary['parse_fail_rate']*100:.1f}%  "
        f"dup_bullets={summary['dup_bullet_rate']*100:.1f}%  "
        f"false_tasks={summary['false_task_rate']*100:.1f}%  "
        f"p50={summary['p50_s']:.2f}s  p95={summary['p95_s']:.2f}s"
    )

    if args.json_out:
        out_path = Path(args.json_out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        report = {
            "label": args.label or args.model or mode,
            "timestamp": dt.datetime.now(dt.timezone.utc).isoformat(),
            "base_url": args.base_url,
            "model": args.model,
            "mode": mode,
            "ctx_size": args.ctx_size,
            "chunk_budget": args.chunk_budget,
            "reduce_max_tokens": args.reduce_max_tokens,
            "prompt_rev": args.prompt_rev,
            "summary": summary,
            "results": results,
        }
        out_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"wrote {out_path}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
