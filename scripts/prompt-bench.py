#!/usr/bin/env python3
"""Prompt/model extraction bench (ADR-0098, Prompt v8b).

Runs the committed case set (scripts/prompt_bench_cases.json) against a
local llama-server over the uniform `/v1/chat/completions` endpoint with
JSON-schema constrained output.

Vision cases default to the two-stage pipeline: Stage 1 Vision Gate
(thinking OFF, strict screen_type/OCR/scene schema) -> deterministic
Rust-equivalent gate -> Stage 2 Prompt v8b text extraction pass. Pass
`--pipeline single-stage` to A/B the old single vision call.

Scores are reported twice per seed/case:
  Raw      - parsed model output before Rust post-processing
  Pipeline - after Rust-equivalent pre/post processing (non-speech gate,
             narrator strip, summary period, due filler/date filtering,
             tag normalization/filter/dedupe/cap-4, list-task collapse)

Examples:
  llama-server -m MODEL.gguf [--mmproj mmproj.gguf] -c 4096 \\
      --host 127.0.0.1 --port 18099 &
  scripts/prompt-bench.py --label qwen35-0.8b-q4km
  scripts/prompt-bench.py --label v2 --prompt-rev dbd1444 --seeds 42,7
  scripts/prompt-bench.py --pipeline single-stage --reasoning --reasoning-budget 192
"""
import argparse
import base64
import datetime as dt
import json
import re
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CASES_PATH = Path(__file__).resolve().parent / "prompt_bench_cases.json"
IMAGES_DIR = Path(__file__).resolve().parent / "prompt_bench_images"
PROMPT_PATH = "crates/essencia-inference/src/prompt.rs"

SCREEN_TYPES = {"lockscreen", "homescreen", "essencia_ui", "useful_content"}
NO_SPEECH_TITLE = "No speech detected"
NO_SPEECH_SUMMARY = "No speech was detected in the audio."
FILLER_DUE_TEXTS = {
    "now", "immediately", "later", "someday", "soon", "asap",
    "right now", "right away", "as soon as possible", "eventually", "whenever",
    "none", "null", "n/a", "unspecified",
}
GENERIC_TAGS = {
    "app", "essencia", "screenshot", "screenshots", "note", "notes",
    "text", "time", "extraction", "capture", "captures", "content",
}
TIME_DATE_TAGS = {
    "today", "tomorrow", "tonight", "yesterday", "morning", "afternoon",
    "evening", "night", "noon", "midnight", "week", "weekend",
    "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday",
    "mon", "tue", "tues", "wed", "thu", "thur", "fri", "sat", "sun",
    "january", "february", "march", "april", "may", "june", "july",
    "august", "september", "october", "november", "december",
    "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec",
}
MONTHS = {
    "january": 1, "jan": 1, "february": 2, "feb": 2, "march": 3, "mar": 3,
    "april": 4, "apr": 4, "may": 5, "june": 6, "jun": 6, "july": 7, "jul": 7,
    "august": 8, "aug": 8, "september": 9, "sep": 9, "sept": 9,
    "october": 10, "oct": 10, "november": 11, "nov": 11, "december": 12, "dec": 12,
}
LIST_ERRAND_VERBS = ("pick up", "get", "buy", "grab", "pack", "bring", "order", "add", "find", "purchase")


def extract_const(src: str, name: str) -> str | None:
    m = re.search(rf'pub const {name}: &str = r#"(.*?)"#;', src, re.S)
    if m:
        return m.group(1)
    m = re.search(rf'pub const {name}: &str = "(.*)";\n', src, re.S)
    if m:
        return m.group(1).replace('\\"', '"').replace("\\n", "\n")
    return None


def load_assets(rev: str | None) -> dict:
    current = (ROOT / PROMPT_PATH).read_text()
    if rev:
        src = subprocess.check_output(
            ["git", "-C", str(ROOT), "show", f"{rev}:{PROMPT_PATH}"], text=True)
    else:
        src = current

    def get(name: str) -> str:
        value = extract_const(src, name) or extract_const(current, name)
        assert value is not None, f"{name} not found"
        return value

    return {
        "system": get("SYSTEM_PROMPT"),
        "vision_gate": get("VISION_GATE_PROMPT"),
        "vision_user": get("VISION_GATE_USER_PROMPT"),
        "extraction_schema": json.loads(get("EXTRACTION_JSON_SCHEMA")),
        "vision_schema": json.loads(get("VISION_GATE_JSON_SCHEMA")),
    }


def chat_completion(port, messages, schema, schema_name, seed,
                    reasoning=False, reasoning_budget=None, max_tokens=512):
    response_format = {
        "type": "json_schema",
        "json_schema": {
            "name": schema_name,
            "strict": True,
            "schema": schema,
        },
    }
    body = {
        "messages": messages,
        "temperature": 0.1,
        "top_p": 0.95,
        "max_tokens": max_tokens,
        "seed": seed,
        "response_format": response_format,
        "chat_template_kwargs": {"enable_thinking": bool(reasoning)},
    }
    if reasoning:
        body["reasoning_effort"] = "low"
    if reasoning_budget is not None:
        body["reasoning_budget"] = reasoning_budget
    data = json.dumps(body).encode()
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/v1/chat/completions",
        data=data,
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(req, timeout=300) as response:
        payload = json.loads(response.read().decode())
    return payload["choices"][0]["message"].get("content") or ""


def image_data_uri(image_path: Path) -> str:
    b64 = base64.b64encode(image_path.read_bytes()).decode()
    suffix = image_path.suffix.lower().lstrip(".") or "png"
    return f"data:image/{suffix};base64,{b64}"


def text_messages(system: str, user_text: str) -> list:
    return [
        {"role": "system", "content": system},
        {"role": "user", "content": user_text},
    ]


def vision_messages(system: str, user_text: str, image_path: Path) -> list:
    return [
        {"role": "system", "content": system},
        {
            "role": "user",
            "content": [
                {"type": "text", "text": user_text},
                {"type": "image_url", "image_url": {"url": image_data_uri(image_path)}},
            ],
        },
    ]


def parse_json(content):
    if not isinstance(content, str):
        return None
    c = re.sub(r"<think>.*?</think>", "", content, flags=re.S).strip()
    c = re.sub(r"^```(?:json)?\s*", "", c)
    c = re.sub(r"\s*```$", "", c).strip()

    def as_dict(value):
        return value if isinstance(value, dict) else None

    try:
        return as_dict(json.loads(c))
    except Exception:
        m = re.search(r"\{.*\}", c, re.S)
        if m:
            try:
                return as_dict(json.loads(m.group(0)))
            except Exception:
                return None
        return None


def parse_vision_gate(content):
    obj = parse_json(content)
    if obj is None:
        return None
    required = {"screen_type", "discard_reason", "ocr_text", "scene"}
    if set(obj.keys()) != required:
        return None
    if obj["screen_type"] not in SCREEN_TYPES:
        return None
    if obj["discard_reason"] is not None and not isinstance(obj["discard_reason"], str):
        return None
    if not isinstance(obj["ocr_text"], str) or not isinstance(obj["scene"], str):
        return None
    return obj


def gate_decision(gate):
    if gate["screen_type"] == "useful_content":
        return True, None, None
    reason = str(gate.get("discard_reason") or "").strip()
    if not reason:
        reason = {
            "lockscreen": "Phone lockscreen",
            "homescreen": "Homescreen",
            "essencia_ui": "Essencia app screen",
        }[gate["screen_type"]]
    return False, reason, None


def combine_scene_ocr(scene: str, ocr: str) -> str:
    if scene and ocr:
        return f"{scene}\n{ocr}"
    return scene or ocr


def stage2_user_text(utterance: str, gate) -> str:
    user = (utterance or "").strip()
    if not gate:
        return user
    scene = str(gate.get("scene", "")).strip()
    ocr = str(gate.get("ocr_text", "")).strip()
    if gate.get("screen_type") == "useful_content":
        if not user:
            return combine_scene_ocr(scene, ocr)
        sections = [user]
        if ocr:
            sections.append(f"Image text: {ocr}")
        if scene:
            sections.append(f"Image scene: {scene}")
        return "\n".join(sections)
    if not user:
        return combine_scene_ocr(scene, ocr)
    return user


def is_bracket_only_nonspeech(text: str) -> bool:
    if not text:
        return False
    rest = []
    saw_bracket = False
    i = 0
    while i < len(text):
        if text[i] == "[":
            saw_bracket = True
            close = text.find("]", i + 1)
            if close == -1:
                return False
            i = close + 1
        else:
            rest.append(text[i])
            i += 1
    return saw_bracket and all(ch.isspace() for ch in rest)


def pre_llm_non_speech_gate(text: str, has_image: bool):
    if has_image or not is_bracket_only_nonspeech(text):
        return None
    return {
        "keep_image": False,
        "discard_reason": None,
        "title": NO_SPEECH_TITLE,
        "summary": NO_SPEECH_SUMMARY,
        "tags": [],
        "extracted_tasks": [],
    }


def ensure_trailing_period(text: str) -> str:
    trimmed = (text or "").strip()
    if not trimmed:
        return ""
    if trimmed.endswith((".", "!", "?", "…")):
        return trimmed
    return trimmed + "."


def strip_narrator_prefix(text: str) -> str:
    trimmed = (text or "").strip()
    lower = trimmed.lower()
    if lower.startswith("remind user to "):
        return "Remind me to " + trimmed[len("remind user to "):]
    for verb in ("requests", "wants", "needs", "asks", "requested", "wanted", "needed", "asked"):
        for lead in ("the user ", "user "):
            pattern = f"{lead}{verb} to "
            if lower.startswith(pattern):
                rest = trimmed[len(pattern):]
                return rest[:1].upper() + rest[1:] if rest else rest
    for lead in ("the user ", "user "):
        if lower.startswith(lead):
            rest = trimmed[len(lead):]
            return rest[:1].upper() + rest[1:] if rest else rest
    return trimmed


def fallback_title(text: str) -> str:
    line = next((line.strip() for line in (text or "").splitlines() if line.strip()), "")
    lowered = line.lower()
    for prefix in (
        "remind me to ", "remember to ", "note to self: ", "add a task: ",
        "add task: ", "todo: ", "task: ", "note: ",
    ):
        if lowered.startswith(prefix):
            lowered = lowered[len(prefix):]
            break
    lowered = lowered.strip()
    if not lowered:
        return "Quick capture"
    return lowered[:1].upper() + lowered[1:]


def looks_clock_token(token: str) -> bool:
    cleaned = token.strip(".,;")
    return any(ch.isdigit() for ch in cleaned) and (
        ":" in cleaned or cleaned.endswith(("am", "pm", "a.m.", "p.m."))
    )


def is_valid_clock_token(token: str) -> bool:
    cleaned = token.strip(".,;").lower()
    if not cleaned:
        return False
    for fmt in ("%H:%M:%S", "%H:%M"):
        try:
            dt.datetime.strptime(cleaned, fmt)
            return True
        except ValueError:
            pass
    normalized = cleaned.replace("a.m.", "am").replace("p.m.", "pm")
    pm = normalized.endswith("pm")
    if pm:
        digits = normalized[:-2]
    elif normalized.endswith("am"):
        digits = normalized[:-2]
    else:
        return False
    digits = digits.strip()
    if ":" in digits:
        h, m = digits.split(":", 1)
    else:
        h, m = digits, "0"
    try:
        hour, minute = int(h), int(m)
    except ValueError:
        return False
    if minute > 59:
        return False
    hour_24h = pm and 13 <= hour <= 23
    return (1 <= hour <= 12) or hour_24h


def is_valid_numeric_date_token(token: str, now: dt.datetime) -> bool:
    date_part, _, time_part = token.partition("t")
    if time_part and not is_valid_clock_token(time_part):
        return False
    if "/" in date_part:
        parts = [p for p in date_part.split("/") if p]
        try:
            if len(parts) == 3 and len(parts[0]) == 4:
                dt.date(int(parts[0]), int(parts[1]), int(parts[2]))
                return True
            if len(parts) == 3:
                a, b, c = (int(p) for p in parts)
                for y, m, d in ((c, a, b), (c, b, a)):
                    try:
                        dt.date(y, m, d)
                        return True
                    except ValueError:
                        pass
                return False
            if len(parts) == 2:
                a, b = (int(p) for p in parts)
                for m, d in ((a, b), (b, a)):
                    try:
                        dt.date(now.year, m, d)
                        return True
                    except ValueError:
                        pass
                return False
        except ValueError:
            return False
        return False
    parts = [p for p in date_part.split("-") if p]
    try:
        if len(parts) == 3 and len(parts[0]) == 4:
            dt.date(int(parts[0]), int(parts[1]), int(parts[2]))
            return True
        if len(parts) == 2:
            a, b = int(parts[0]), int(parts[1])
            for m, d in ((a, b), (b, a)):
                try:
                    dt.date(now.year, m, d)
                    return True
                except ValueError:
                    pass
    except ValueError:
        return False
    return False


def is_invalid_date_text(raw: str, now: dt.datetime) -> bool:
    tokens = [
        token.strip(" ,;()\"'").lower()
        for token in raw.split()
        if token.strip(" ,;()\"'")
    ]
    month = None
    day_numbers = []
    for token in tokens:
        if looks_clock_token(token):
            if not is_valid_clock_token(token):
                return True
            continue
        if (
            ("-" in token or "/" in token)
            and any(ch.isdigit() for ch in token)
            and all(ch.isdigit() or ch in "-/.t:" for ch in token)
        ):
            if not is_valid_numeric_date_token(token, now):
                return True
            continue
        alphabetic = "".join(ch for ch in token if ch.isalpha())
        if month is None and alphabetic in MONTHS:
            month = MONTHS[alphabetic]
            continue
        core = token.strip(".,;:!?()[]")
        if core.isdigit():
            day_numbers.append(int(core))
    if month is not None:
        year = next((n for n in day_numbers if n >= 1000), now.year)
        day = next((n for n in day_numbers if n < 1000), None)
        if day is not None:
            try:
                dt.date(year, month, day)
            except ValueError:
                return True
    return False


def sanitize_due_text(raw: str, now: dt.datetime) -> str | None:
    if not isinstance(raw, str):
        return None
    trimmed = raw.strip()
    if not trimmed:
        return None
    key = " ".join(trimmed.lower().strip(".,;!?").split())
    if key in FILLER_DUE_TEXTS:
        return None
    if is_invalid_date_text(trimmed, now):
        return None
    return trimmed


def is_time_or_date_tag(tag: str) -> bool:
    if tag in TIME_DATE_TAGS:
        return True
    if not any(ch.isdigit() for ch in tag):
        return False
    if all(ch.isdigit() or ch in ":-/.amp" for ch in tag):
        return True
    parts = [part for part in re.split(r"[^a-z]+", tag) if part]
    return any(part in MONTHS or part in TIME_DATE_TAGS for part in parts)


def normalize_tags_py(tags) -> list:
    out = []
    for raw in tags:
        lowered = str(raw).strip().lstrip("#").strip().lower()
        if not lowered:
            continue
        tag = "-".join(lowered.split()).strip("-")
        if not tag or is_time_or_date_tag(tag) or tag in GENERIC_TAGS:
            continue
        if tag in out:
            continue
        out.append(tag)
        if len(out) == 4:
            break
    return out


def split_list_verb(title: str):
    trimmed = title.strip()
    lowered = trimmed.lower()
    best = None
    for verb in LIST_ERRAND_VERBS:
        if lowered.startswith(verb) and (len(lowered) == len(verb) or lowered[len(verb)] == " "):
            if best is None or len(verb) > len(best):
                best = verb
    if best is None:
        return None
    item = trimmed[len(best):].strip().strip(".,!?")
    return (best, item) if item else None


def collapse_list_tasks(tasks: list) -> list:
    groups = []
    for task in tasks:
        due_key = str(task.get("due_text") or "").strip().lower()
        split = split_list_verb(task.get("title", ""))
        if split is None:
            groups.append({"verb": "", "due": due_key, "items": [], "first": task})
            continue
        verb, item = split
        group = next(
            (g for g in groups if g["verb"] == verb and g["due"] == due_key), None
        )
        if group is None:
            groups.append({"verb": verb, "due": due_key, "items": [item], "first": task})
        elif item.lower() not in [x.lower() for x in group["items"]]:
            group["items"].append(item)
    out = []
    for group in groups:
        if not group["verb"] or len(group["items"]) < 2:
            out.append(group["first"])
            continue
        combined = f"{group['verb'].capitalize()} {', '.join(group['items'])}"
        merged = dict(group["first"])
        merged["title"] = combined[:160]
        out.append(merged)
    return out


def postprocess(obj, utterance: str, now: dt.datetime):
    """Rust-equivalent deterministic post-processing from pipeline.rs."""
    if not isinstance(obj, dict):
        return None
    out = dict(obj)
    title = strip_narrator_prefix(str(out.get("title", "")).strip())
    if not title:
        title = fallback_title(utterance)
    summary = str(out.get("summary", "")).strip()
    if not summary:
        summary = title
    else:
        summary = strip_narrator_prefix(summary)
    summary = ensure_trailing_period(summary)
    out["title"] = title
    out["summary"] = summary
    raw_tags = out.get("tags") if isinstance(out.get("tags"), list) else []
    out["tags"] = normalize_tags_py(raw_tags)

    tasks = []
    raw_tasks = out.get("extracted_tasks") if isinstance(out.get("extracted_tasks"), list) else []
    for task in raw_tasks:
        if not isinstance(task, dict):
            continue
        task_title = strip_narrator_prefix(str(task.get("title", "")).strip())
        if not task_title:
            continue
        entry = {"title": task_title}
        due = sanitize_due_text(task.get("due_text"), now) if task.get("due_text") is not None else None
        if due is not None:
            entry["due_text"] = due
        tasks.append(entry)
    out["extracted_tasks"] = collapse_list_tasks(tasks)
    return out


def style_flags(obj):
    if not obj:
        return ["PARSE-FAIL"]
    f = []
    title = str(obj.get("title", ""))
    summary = str(obj.get("summary", ""))
    tags = [str(t) for t in obj.get("tags", [])] if isinstance(obj.get("tags"), list) else []
    if re.search(r'(^|\b)(the\s+user|user\s+(wants|requests|needs|missed|asked|is|provided)|remind\s+user)\b', summary, re.I) or re.match(r'^\s*user\b', summary, re.I):
        f.append("narrator")
    if re.search(r'\b(not a screenshot|extracted|provided|no specific task|not currently)\b', summary, re.I):
        f.append("meta")
    if title and title.strip().lower().rstrip('.') == summary.strip().lower().rstrip('.'):
        f.append("title==summary")
    if summary and not summary.rstrip().endswith(('.', '!', '?')):
        f.append("fragment")
    words = [w for w in title.split() if w.isalpha()]
    if len(words) > 2 and all(w[:1].isupper() for w in words):
        f.append("TitleCase")
    if title.startswith("Screenshot of"):
        f.append("generic-title")
    if any(re.fullmatch(r'(today|tomorrow|tonight|monday|tuesday|wednesday|thursday|friday|saturday|sunday|\d{1,2}:\d{2}|\d+[ap]m)', t.lower()) for t in tags):
        f.append("time-tags")
    if any(t.lower() in ('app', 'essencia', 'screenshot', 'note', 'text', 'time') for t in tags):
        f.append("generic-tags")
    return f


def check_expectations(obj, expect):
    """Return list of failure strings (empty = pass)."""
    if not obj:
        return ["parse-fail"]
    fails = []
    title = str(obj.get("title", "")).lower()
    summary = str(obj.get("summary", "")).lower()
    tasks = obj.get("extracted_tasks") or []
    task_titles = [str(t.get("title", "")).lower() for t in tasks if isinstance(t, dict)]
    dues = [str(t.get("due_text", "")).strip().lower() for t in tasks if isinstance(t, dict) and t.get("due_text")]
    for needle in expect.get("summary_contains", []) + expect.get("summary_contains_all", []):
        if needle.lower() not in summary:
            fails.append(f"summary lacks {needle!r}")
    if expect.get("summary_contains_any"):
        if not any(n.lower() in summary for n in expect["summary_contains_any"]):
            fails.append(f"summary lacks any of {expect['summary_contains_any']}")
    for needle in expect.get("summary_not_contains", []):
        if needle.lower() in summary:
            fails.append(f"summary contains {needle!r}")
    for needle in expect.get("title_contains", []):
        if needle.lower() not in title:
            fails.append(f"title lacks {needle!r}")
    if expect.get("task_contains"):
        if not any(n.lower() in t for t in task_titles for n in expect["task_contains"]):
            fails.append(f"no task containing {expect['task_contains']}")
    if "task_count_min" in expect and len(task_titles) < expect["task_count_min"]:
        fails.append(f"tasks {len(task_titles)} < min {expect['task_count_min']}")
    if "task_count_max" in expect and len(task_titles) > expect["task_count_max"]:
        fails.append(f"tasks {len(task_titles)} > max {expect['task_count_max']}")
    if expect.get("tasks_empty") and task_titles:
        fails.append(f"expected no tasks, got {task_titles}")
    if expect.get("due_empty") and dues:
        fails.append(f"expected no due_text, got {dues}")
    if expect.get("due_contains"):
        if not any(n.lower() in d for d in dues for n in expect["due_contains"]):
            fails.append(f"no due containing {expect['due_contains']} (dues={dues})")
    if expect.get("keep_image") is not None and obj.get("keep_image") != expect["keep_image"]:
        fails.append(f"keep_image={obj.get('keep_image')} expected {expect['keep_image']}")
    return fails


def run_case(case, assets, args, seed, now):
    utterance = case.get("utterance", "")
    image_name = case.get("image")
    has_image = bool(image_name)
    gate = None
    raw = None
    model_calls = 0

    # Pre-LLM bracket-only non-speech gate (no image only).
    if not has_image:
        gated = pre_llm_non_speech_gate(utterance, has_image)
        if gated is not None:
            return gated, postprocess(gated, utterance, now), 0, None

    extraction_schema = assets["extraction_schema"]
    if has_image and args.pipeline == "two-stage":
        image_path = IMAGES_DIR / image_name
        content = chat_completion(
            args.port,
            vision_messages(assets["vision_gate"], assets["vision_user"], image_path),
            assets["vision_schema"],
            "vision_gate",
            seed,
            reasoning=False,
            reasoning_budget=None,
        )
        model_calls += 1
        gate = parse_vision_gate(content)
        gate_keep, gate_reason, _ = gate_decision(gate) if gate else (True, None, None)
        if gate is not None and not gate_keep and not (utterance or "").strip():
            scene = ensure_trailing_period(str(gate.get("scene", "")).strip())
            raw = {
                "title": gate_reason or "Discarded screenshot",
                "summary": scene,
                "tags": [],
                "extracted_tasks": [],
                "keep_image": False,
                "discard_reason": gate_reason,
            }
            processed = postprocess(raw, utterance, now)
            return raw, processed, model_calls, gate
        user_text = stage2_user_text(utterance, gate)
        content = chat_completion(
            args.port,
            text_messages(assets["system"], user_text),
            extraction_schema,
            "extraction",
            seed,
            reasoning=args.reasoning,
            reasoning_budget=args.reasoning_budget,
        )
        model_calls += 1
        raw = parse_json(content)
        if raw is not None:
            raw["keep_image"] = gate_keep
            raw["discard_reason"] = gate_reason
    elif has_image:
        image_path = IMAGES_DIR / image_name
        content = chat_completion(
            args.port,
            vision_messages(assets["system"], utterance or "Describe this image.", image_path),
            extraction_schema,
            "extraction",
            seed,
            reasoning=args.reasoning,
            reasoning_budget=args.reasoning_budget,
        )
        model_calls += 1
        raw = parse_json(content)
        if raw is not None:
            raw.setdefault("keep_image", True)
            raw.setdefault("discard_reason", None)
    else:
        content = chat_completion(
            args.port,
            text_messages(assets["system"], utterance),
            extraction_schema,
            "extraction",
            seed,
            reasoning=args.reasoning,
            reasoning_budget=args.reasoning_budget,
        )
        model_calls += 1
        raw = parse_json(content)

    processed = postprocess(raw, utterance, now)
    return raw, processed, model_calls, gate


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--label", default="model", help="label for the summary line")
    ap.add_argument("--port", type=int, default=18099)
    ap.add_argument("--prompt-rev", default=None, help="git rev to take SYSTEM_PROMPT from (default: worktree)")
    ap.add_argument("--strip-examples", action="store_true",
                    help="truncate the prompt at the first EXAMPLE block (keep rules, drop worked examples)")
    ap.add_argument("--seeds", default="42", help="comma-separated seeds")
    ap.add_argument("--filter", default="", help="only run cases whose id contains this")
    ap.add_argument("--strict", action="store_true", help="exit 1 if any Pipeline case fails")
    ap.add_argument("--pipeline", choices=["two-stage", "single-stage"], default="two-stage",
                    help="vision pipeline: two-stage gate (default) or single-stage A/B")
    ap.add_argument("--reasoning", action="store_true",
                    help="enable thinking for Stage 2 / single-stage extraction calls")
    ap.add_argument("--reasoning-budget", type=int, default=None,
                    help="reasoning token budget forwarded with the request (e.g. 192)")
    args = ap.parse_args()

    cases = json.loads(CASES_PATH.read_text())
    if args.filter:
        cases = [c for c in cases if args.filter in c["id"]]
    assets = load_assets(args.prompt_rev)
    system = assets["system"]
    if args.strip_examples and "EXAMPLE" in system:
        system = system[:system.index("EXAMPLE")].rstrip() + (
            " Follow this style: concrete sentence-case title, "
            "complete-sentence summary, topical tags only."
        )
        assets["system"] = system
    print(
        f"prompt chars={len(system)} cases={len(cases)} seeds={args.seeds} "
        f"rev={args.prompt_rev or 'worktree'} pipeline={args.pipeline} "
        f"reasoning={args.reasoning} budget={args.reasoning_budget}"
    )

    hard_flags = {"narrator", "meta", "PARSE-FAIL"}
    raw_total = pipe_total = total = 0
    raw_clean_total = pipe_clean_total = 0
    for seed in [int(s) for s in args.seeds.split(",") if s.strip()]:
        raw_passed = pipe_passed = raw_clean = pipe_clean = 0
        now = dt.datetime.now()
        for case in cases:
            expect = case.get("expect", {})
            t0 = time.time()
            try:
                raw, processed, calls, gate = run_case(case, assets, args, seed, now)
            except Exception as e:
                tag = "SKIP-VISION" if case.get("image") else "ERROR"
                print(f"[{case['id']}] {tag} {e}")
                continue
            elapsed = time.time() - t0
            raw_flags = style_flags(raw)
            pipe_flags = style_flags(processed)
            raw_fails = check_expectations(raw, expect)
            pipe_fails = check_expectations(processed, expect)
            raw_ok = not raw_fails and not any(f in hard_flags for f in raw_flags)
            pipe_ok = not pipe_fails and not any(f in hard_flags for f in pipe_flags)
            raw_passed += 1 if raw_ok else 0
            pipe_passed += 1 if pipe_ok else 0
            raw_clean += 1 if (raw_ok and not raw_flags) else 0
            pipe_clean += 1 if (pipe_ok and not pipe_flags) else 0

            def fail_str(fails):
                return (" FAIL:" + "; ".join(fails)) if fails else ""

            obj = processed or {}
            tasks = obj.get("extracted_tasks") or []
            tstr = "; ".join(
                f"{t.get('title','')}@{t.get('due_text','')}".rstrip("@")
                for t in tasks if isinstance(t, dict)
            )
            gate_str = gate["screen_type"] if gate else "-"
            print(
                f"[{case['id']}] ({elapsed:.1f}s) calls={calls} gate={gate_str} "
                f"Raw[{'ok' if raw_ok else 'FAIL'},{','.join(raw_flags) or 'ok'}]"
                f"{fail_str(raw_fails)} "
                f"Pipeline[{'ok' if pipe_ok else 'FAIL'},{','.join(pipe_flags) or 'ok'}]"
                f"{fail_str(pipe_fails)} "
                f"T={obj.get('title')!r} S={obj.get('summary')!r} "
                f"tags={obj.get('tags')} tasks=[{tstr}] keep={obj.get('keep_image')}"
            )
        print(
            f"== {args.label} seed={seed}: Raw {raw_passed}/{len(cases)} "
            f"(clean_style {raw_clean}/{len(cases)}) | "
            f"Pipeline {pipe_passed}/{len(cases)} (clean_style {pipe_clean}/{len(cases)})"
        )
        raw_passed_total = raw_passed
        pipe_passed_total = pipe_passed
        raw_total += raw_passed_total
        pipe_total += pipe_passed_total
        raw_clean_total += raw_clean
        pipe_clean_total += pipe_clean
        total += len(cases)
    print(
        f"== {args.label} TOTAL: Raw score {raw_total}/{total} "
        f"(clean_style {raw_clean_total}/{total}) | "
        f"Pipeline score {pipe_total}/{total} (clean_style {pipe_clean_total}/{total})"
    )
    sys.exit(1 if (args.strict and pipe_total < total) else 0)


if __name__ == "__main__":
    main()
