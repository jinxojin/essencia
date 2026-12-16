#!/usr/bin/env python3
"""Prompt/model extraction bench (ADR-0098).

Runs the committed case set (scripts/prompt_bench_cases.json) against
a local llama-server and scores the outputs: expectations per case
plus style flags (narrator voice, meta leakage, fragments, echo
titles, time/generic tags).

Text cases use the raw /completion endpoint with the exact ChatML
rendering the native path uses (extension: hand-rendered prompt +
empty think prefill). Vision cases use /v1/chat/completions with a
data-URI image — an approximation of the mtmd path; start the server
with --mmproj <projector> to enable them (others report SKIP-VISION).

Examples:
  llama-server -m MODEL.gguf [--mmproj mmproj.gguf] -c 4096 \\
      --host 127.0.0.1 --port 18099 &
  scripts/prompt-bench.py --label qwen35-0.8b-q4km
  scripts/prompt-bench.py --label v2 --prompt-rev dbd1444 --seeds 42,7
"""
import argparse, base64, json, re, subprocess, sys, time, urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CASES_PATH = Path(__file__).resolve().parent / "prompt_bench_cases.json"
IMAGES_DIR = Path(__file__).resolve().parent / "prompt_bench_images"
PROMPT_PATH = "crates/essencia-inference/src/prompt.rs"


def extract_prompt(src: str) -> str:
    m = re.search(r'pub const SYSTEM_PROMPT: &str = "(.*)";\n', src, re.S)
    assert m, "SYSTEM_PROMPT not found"
    return m.group(1).replace('\\"', '"')


def load_prompt(rev: str | None) -> str:
    if rev:
        src = subprocess.check_output(
            ["git", "-C", str(ROOT), "show", f"{rev}:{PROMPT_PATH}"], text=True)
    else:
        src = (ROOT / PROMPT_PATH).read_text()
    return extract_prompt(src)


def chatml(system, user):
    return (f"<|im_start|>system\n{system}<|im_end|>\n<|im_start|>user\n{user}"
            f"<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n")


def complete_text(port, prompt, seed):
    body = json.dumps({
        "prompt": prompt, "temperature": 0.1, "top_p": 0.95,
        "n_predict": 512, "cache_prompt": False, "seed": seed,
        "stop": ["<|im_end|>"],
    }).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{port}/completion", data=body,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=300) as r:
        return json.loads(r.read().decode()).get("content", "")


def complete_vision(port, system, utterance, image_path, seed):
    b64 = base64.b64encode(image_path.read_bytes()).decode()
    body = json.dumps({
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": [
                {"type": "text", "text": utterance or "Describe this image."},
                {"type": "image_url", "image_url": {"url": f"data:image/png;base64,{b64}"}},
            ]},
        ],
        "temperature": 0.1, "top_p": 0.95, "max_tokens": 512, "seed": seed,
        # Mirror the native path's empty-think prefill: without this
        # the chat template lets the model reason (or emit nothing).
        "chat_template_kwargs": {"enable_thinking": False},
    }).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{port}/v1/chat/completions",
                                 data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=300) as r:
        return json.loads(r.read().decode())["choices"][0]["message"]["content"]


def parse_json(content):
    c = content.strip().strip('`')
    def as_dict(value):
        return value if isinstance(value, dict) else None
    try:
        return as_dict(json.loads(c))
    except Exception:
        m = re.search(r'\{.*\}', c, re.S)
        if m:
            try:
                return as_dict(json.loads(m.group(0)))
            except Exception:
                return None
        return None


def style_flags(obj):
    if not obj:
        return ["PARSE-FAIL"]
    f = []
    title = str(obj.get("title", "")); summary = str(obj.get("summary", ""))
    tags = [str(t) for t in obj.get("tags", [])] if isinstance(obj.get("tags"), list) else []
    if re.search(r'(^|\b)(the\s+user|user\s+(wants|requests|needs|missed|asked|is|provided)|remind\s+user)\b', summary, re.I) or re.match(r'^\s*user\b', summary, re.I): f.append("narrator")
    if re.search(r'\b(not a screenshot|extracted|provided|no specific task|not currently)\b', summary, re.I): f.append("meta")
    if title and title.strip().lower().rstrip('.') == summary.strip().lower().rstrip('.'): f.append("title==summary")
    if summary and not summary.rstrip().endswith(('.', '!', '?')): f.append("fragment")
    words = [w for w in title.split() if w.isalpha()]
    if len(words) > 2 and all(w[:1].isupper() for w in words): f.append("TitleCase")
    if title.startswith("Screenshot of"): f.append("generic-title")
    if any(re.fullmatch(r'(today|tomorrow|tonight|monday|tuesday|wednesday|thursday|friday|saturday|sunday|\d{1,2}:\d{2}|\d+[ap]m)', t.lower()) for t in tags): f.append("time-tags")
    if any(t.lower() in ('app', 'essencia', 'screenshot', 'note', 'text', 'time') for t in tags): f.append("generic-tags")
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
        if needle.lower() not in summary: fails.append(f"summary lacks {needle!r}")
    if expect.get("summary_contains_any"):
        if not any(n.lower() in summary for n in expect["summary_contains_any"]):
            fails.append(f"summary lacks any of {expect['summary_contains_any']}")
    for needle in expect.get("summary_not_contains", []):
        if needle.lower() in summary: fails.append(f"summary contains {needle!r}")
    for needle in expect.get("title_contains", []):
        if needle.lower() not in title: fails.append(f"title lacks {needle!r}")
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


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--label", default="model", help="label for the summary line")
    ap.add_argument("--port", type=int, default=18099)
    ap.add_argument("--prompt-rev", default=None, help="git rev to take SYSTEM_PROMPT from (default: worktree)")
    ap.add_argument("--strip-examples", action="store_true",
                    help="truncate the prompt at the first EXAMPLE block (keep rules, drop worked examples)")
    ap.add_argument("--seeds", default="42", help="comma-separated seeds")
    ap.add_argument("--filter", default="", help="only run cases whose id contains this")
    ap.add_argument("--strict", action="store_true", help="exit 1 if any case fails")
    args = ap.parse_args()

    cases = json.loads(CASES_PATH.read_text())
    if args.filter:
        cases = [c for c in cases if args.filter in c["id"]]
    system = load_prompt(args.prompt_rev)
    if args.strip_examples and "EXAMPLE" in system:
        system = system[:system.index("EXAMPLE")].rstrip() + (
            " Follow this style: concrete sentence-case title, "
            "complete-sentence summary, topical tags only."
        )
    print(f"prompt chars={len(system)} cases={len(cases)} seeds={args.seeds} rev={args.prompt_rev or 'worktree'}")

    total_pass = total_clean = total = 0
    hard_flags = {"narrator", "meta", "PARSE-FAIL"}
    for seed in [int(s) for s in args.seeds.split(",") if s.strip()]:
        passed = clean = 0
        for case in cases:
            expect = case.get("expect", {})
            t0 = time.time()
            try:
                if case.get("image"):
                    content = complete_vision(args.port, system, case["utterance"],
                                              IMAGES_DIR / case["image"], seed)
                else:
                    content = complete_text(args.port, chatml(system, case["utterance"]), seed)
            except Exception as e:
                tag = "SKIP-VISION" if case.get("image") else "ERROR"
                print(f"[{case['id']}] {tag} {e}")
                continue
            dt = time.time() - t0
            obj = parse_json(content)
            flags = style_flags(obj)
            fails = check_expectations(obj, expect)
            hard = [f for f in flags if f in hard_flags]
            ok = not fails and not hard
            passed += 1 if ok else 0
            clean += 1 if (ok and not flags) else 0
            tasks = (obj or {}).get("extracted_tasks") or []
            tstr = "; ".join(f"{t.get('title','')}@{t.get('due_text','')}".rstrip('@')
                             for t in tasks if isinstance(t, dict))
            flag_str = ",".join(flags) if flags else "ok"
            fail_str = (" FAIL:" + "; ".join(fails)) if fails else ""
            print(f"[{case['id']}] ({dt:.1f}s) [{flag_str}]{fail_str} "
                  f"T={(obj or {}).get('title')!r} S={(obj or {}).get('summary')!r} "
                  f"tags={(obj or {}).get('tags')} tasks=[{tstr}] keep={(obj or {}).get('keep_image')}")
        print(f"== {args.label} seed={seed}: pass {passed}/{len(cases)} (clean_style {clean}/{len(cases)})")
        total_pass += passed; total_clean += clean; total += len(cases)
    print(f"== {args.label} TOTAL: {total_pass}/{total} (clean_style {total_clean}/{total})")
    sys.exit(1 if (args.strict and total_pass < total) else 0)


if __name__ == "__main__":
    main()
