#!/usr/bin/env python3
"""Stdlib-only adb driver for the debug-only capture harness.

Streams ONLY the fixture files the selected suite references (PNGs from
``fixtures/``, committed ``.txt`` transcripts from
``fixtures/transcripts/``) into the debug app's OWNED internal harness
dir ``files/debug_harness/`` (created/read/written via ``run-as <pkg>``
so the app UID never hits EACCES on shell-owned storage), broadcasts
``dev.essencia.mobile.DEBUG_CAPTURE`` for every case in the selected
suite (``--suite llama`` -> ``fixtures.json`` (default),
``litert`` -> ``fixtures_litert.json``, ``tape`` ->
``fixtures_tape.json``; in file order — cold/warm pairs depend on it),
polls each atomic ``results/<run_id>.json``, pulls it back with raw
binary ``adb exec-out`` bytes into ``runs/<timestamp>/``, runs the
assertions, and prints a compact Markdown scoreboard (with a prominent
engine/model header). Exits non-zero on any device, run, or assertion
failure.

The tape suite is transcript-fed: every case references a committed
``fixtures/transcripts/tape_*.txt`` file (no audio ships, nothing is
generated), forwarded as the ``transcript`` extra.

Requires only the Python 3 standard library and an ``adb`` binary on
PATH. ``--self-test`` exercises the assertion engine offline (no
device needed).
"""

import argparse
import json
import shlex
import subprocess
import sys
import tempfile
import time
from datetime import datetime
from pathlib import Path

DEFAULT_PKG = "dev.essencia.mobile.debug"
ACTION = "dev.essencia.mobile.DEBUG_CAPTURE"
HARNESS_DIR = "debug_harness"
POLL_INTERVAL_S = 1.0
DEFAULT_TIMEOUT_S = 180.0
FIXTURES_DIR = Path(__file__).resolve().parent / "fixtures"
RUNS_ROOT = Path(__file__).resolve().parent / "runs"
# --suite -> committed fixtures file (all suites live in fixtures/ next
# to their PNGs and transcripts).
SUITE_FIXTURE_FILES = {
    "llama": "fixtures.json",
    "litert": "fixtures_litert.json",
    "tape": "fixtures_tape.json",
}
# Broadcast extras forwarded verbatim when the case (or --model) sets them.
FORWARDED_EXTRAS = ("image", "audio", "transcript", "text", "model", "tags", "markers")


# ---------------------------------------------------------------------------
# adb plumbing
# ---------------------------------------------------------------------------


def adb(args, serial=None, timeout=30):
    """Run one adb command in text mode; returns the CompletedProcess."""
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += args
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)


def adb_bytes(args, serial=None, timeout=30, input=None):
    """Run one adb command in raw binary mode (no text decoding).

    Used for fixture push (stdin bytes) and result pull (stdout bytes)
    so PNG/WAV payloads and UTF-8 JSON are never mangled. Returns the
    CompletedProcess with ``capture_output=True`` and no ``text=True``.
    """
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += args
    return subprocess.run(cmd, capture_output=True, input=input, timeout=timeout)


def attached_devices():
    """Serials of devices currently in the `device` state."""
    res = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=15)
    devices = []
    for line in res.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            devices.append(parts[0])
    return devices


def harness_paths(pkg):
    """App-owned harness dirs, relative to the app's data directory
    (what ``run-as <pkg>`` sees as its cwd). Never shell-owned external
    storage — that is what caused the EACCES bug."""
    base = f"files/{HARNESS_DIR}"
    return {"base": base, "fixtures": f"{base}/fixtures", "results": f"{base}/results"}


def resolve_fixture_file(kind, name, fixtures_dir):
    """Local path for one referenced fixture: images live in
    ``fixtures/``; transcripts resolve under ``fixtures/transcripts/``
    first (the committed bench layout), then ``fixtures/``. Returns None
    when nothing matches."""
    roots = [Path(fixtures_dir)]
    if kind == "transcript":
        roots.insert(0, Path(fixtures_dir) / "transcripts")
    for root in roots:
        candidate = root / name
        if candidate.is_file():
            return candidate
    return None


def parse_case_filter(values):
    """Flatten repeatable ``--case`` flags (each may carry comma-separated
    IDs) into an ordered, de-duplicated list of requested case IDs."""
    requested = []
    for value in values or []:
        for piece in str(value).split(","):
            case_id = piece.strip()
            if case_id and case_id not in requested:
                requested.append(case_id)
    return requested


def select_cases(cases, requested):
    """(selected, unknown) for the requested IDs: ``selected`` keeps suite
    order, and ``unknown`` lists the requested IDs the suite has no case
    for (the runner fail-fasts on those before pushing anything)."""
    if not requested:
        return list(cases), []
    wanted = set(requested)
    selected = [case for case in cases if case.get("id") in wanted]
    known = {case.get("id") for case in cases}
    unknown = [case_id for case_id in requested if case_id not in known]
    return selected, unknown


def collect_fixture_files(cases, fixtures_dir):
    """(local paths, missing names) for every image/audio/transcript a
    case references, in first-reference order. Pushing only what the
    suite uses keeps a tape sweep off multi-hundred-MB unrelated
    fixtures."""
    found = []
    missing = []
    seen = set()
    for case in cases:
        for kind in ("image", "audio", "transcript"):
            name = case.get(kind)
            if not name or name in seen:
                continue
            seen.add(name)
            local = resolve_fixture_file(kind, name, fixtures_dir)
            if local is None:
                missing.append((kind, name))
            else:
                found.append(local)
    return found, missing


def push_fixtures(serial, pkg, files):
    """Create the app-owned harness dirs, then stream each referenced
    fixture file (PNGs, transcripts) in as raw binary stdin through
    run-as."""
    paths = harness_paths(pkg)
    res = adb(
        ["shell", "run-as", pkg, "mkdir", "-p", paths["fixtures"], paths["results"]],
        serial,
    )
    if res.returncode != 0:
        raise RuntimeError(f"run-as mkdir failed: {res.stderr.strip()}")
    pushed = []
    for local in files:
        remote = shlex.quote(f"{paths['fixtures']}/{local.name}")
        res = adb_bytes(
            ["exec-in", "run-as", pkg, "sh", "-c", f"cat > {remote}"],
            serial,
            timeout=300,
            input=local.read_bytes(),
        )
        if res.returncode != 0:
            raise RuntimeError(
                f"fixture push {local.name} failed: "
                f"{res.stderr.decode('utf-8', 'replace').strip()}"
            )
        pushed.append(local.name)
    return pushed


def clear_results(serial, pkg):
    paths = harness_paths(pkg)
    adb(
        ["shell", "run-as", pkg, "sh", "-c",
         shlex.quote(f"rm -f {paths['results']}/*.json {paths['results']}/*.tmp")],
        serial,
    )


def format_extra_value(value):
    """One broadcast extra as a string: a JSON list (tags, markers) is
    comma-joined — the receiver parses comma-separated extras, never a
    Python list repr. Pure — self-tested."""
    if isinstance(value, (list, tuple)):
        return ",".join(str(v) for v in value)
    return str(value)


def broadcast_case(serial, pkg, case, model_override=None):
    cmd = ["shell", "am", "broadcast", "-p", pkg, "-a", ACTION,
           "--es", "run_id", shlex.quote(case["id"])]
    for extra in FORWARDED_EXTRAS:
        value = case.get(extra)
        if extra == "model" and not value:
            # --model pins the engine for the whole sweep; a case-level
            # `model` always wins.
            value = model_override
        if value:
            cmd += ["--es", extra, shlex.quote(format_extra_value(value))]
    if case.get("clear_cache"):
        cmd += ["--ez", "clear_cache", "true"]
    # The receiver hands off to DebugCaptureService and returns
    # immediately (no goAsync() held across inference — that was the
    # 60s broadcast ANR), so this returns fast; the generous timeout
    # is belt-and-braces for slow broadcast delivery.
    res = adb(cmd, serial, timeout=180)
    if res.returncode != 0:
        raise RuntimeError(f"broadcast {case['id']} failed: {res.stderr.strip()}")


def force_stop(serial, pkg):
    """Kill the app process outright (a cold start, like Settings >
    Force stop) so the next case proves the disk tier of the prefix
    cache survives process death. The 2s settle keeps the following
    broadcast from racing the process teardown."""
    res = adb(["shell", "am", "force-stop", pkg], serial)
    if res.returncode != 0:
        raise RuntimeError(f"force-stop {pkg} failed: {res.stderr.strip()}")
    time.sleep(2)


def wait_for_result(serial, pkg, run_id, timeout_s):
    """Poll for the atomic result file; returns its remote path or None."""
    paths = harness_paths(pkg)
    remote = f"{paths['results']}/{run_id}.json"
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        res = adb(["shell", "run-as", pkg, "test", "-f", remote], serial)
        if res.returncode == 0:
            return remote
        time.sleep(POLL_INTERVAL_S)
    return None


def pull_result(serial, pkg, remote, local):
    """Pull one result as raw bytes via `exec-out run-as cat` and write
    them straight to disk (no text mode, so JSON bytes stay intact)."""
    res = adb_bytes(["exec-out", "run-as", pkg, "cat", remote], serial, timeout=60)
    if res.returncode != 0:
        return False
    local.write_bytes(res.stdout)
    return True


# ---------------------------------------------------------------------------
# Assertions
# ---------------------------------------------------------------------------


def report_text(result):
    """Case-insensitive haystack over every user-visible output field."""
    stage2 = result.get("stage2_output") or {}
    whisper = result.get("whisper") or {}
    parts = []
    for key in ("title", "summary", "body", "image_caption"):
        value = stage2.get(key)
        if isinstance(value, str):
            parts.append(value)
    transcript = whisper.get("transcript")
    if isinstance(transcript, str):
        parts.append(transcript)
    tags = stage2.get("tags")
    if isinstance(tags, list):
        parts.extend(str(tag) for tag in tags)
    tasks = stage2.get("tasks")
    if isinstance(tasks, list):
        for task in tasks:
            if isinstance(task, dict) and isinstance(task.get("title"), str):
                parts.append(task["title"])
    return "\n".join(parts).lower()


def check_case(case, result, results_by_id):
    """Run one case's expectations; returns (ok, [failure messages])."""
    failures = []
    if not result.get("ok"):
        return False, [f"run reported failure: {result.get('error')}"]
    expect = case.get("expect") or {}
    text = report_text(result)
    stage2 = result.get("stage2_output") or {}
    whisper = result.get("whisper") or {}
    timings = result.get("timings") or {}
    for needle in expect.get("expect_contains", []):
        if needle.lower() not in text:
            failures.append(f"missing expected text: {needle!r}")
    for needle in expect.get("expect_not_contains", []):
        if needle.lower() in text:
            failures.append(f"unexpected text present: {needle!r}")
    if "expect_discarded" in expect:
        actual = (result.get("stage2_output") or {}).get("ai_discarded_image")
        if actual is not expect["expect_discarded"]:
            failures.append(
                f"ai_discarded_image={actual!r}, expected {expect['expect_discarded']!r}"
            )
    if "expect_prefix_cache_hit" in expect:
        actual = (result.get("timings") or {}).get("prefix_cache_hit")
        if actual is not expect["expect_prefix_cache_hit"]:
            failures.append(
                f"timings.prefix_cache_hit={actual!r}, "
                f"expected {expect['expect_prefix_cache_hit']!r}"
            )
    reference = expect.get("expect_prefill_lt_case")
    if reference:
        this_prefill = (result.get("timings") or {}).get("prefill_ms")
        ref_result = results_by_id.get(reference) or {}
        ref_prefill = (ref_result.get("timings") or {}).get("prefill_ms")
        if this_prefill is None or ref_prefill is None:
            failures.append(
                f"prefill comparison unavailable (this={this_prefill!r}, "
                f"{reference}={ref_prefill!r})"
            )
        elif not int(this_prefill) < int(ref_prefill):
            failures.append(
                f"prefill_ms {this_prefill} not < {reference} {ref_prefill}"
            )
    match_reference = expect.get("expect_match_output_case")
    if match_reference:
        # Extraction parity across a process kill: the warm run's
        # user-visible stage-2 fields must equal the reference case's
        # exactly (a disk-tier restore that drifts is a real failure).
        ref_stage2 = (results_by_id.get(match_reference) or {}).get("stage2_output") or {}
        this_stage2 = result.get("stage2_output") or {}
        for field in ("title", "summary", "tasks"):
            if this_stage2.get(field) != ref_stage2.get(field):
                failures.append(
                    f"stage2_output.{field} {this_stage2.get(field)!r} != "
                    f"{match_reference} {ref_stage2.get(field)!r}"
                )
    # --- Field-scoped expectations -------------------------------------
    # Each one reads a SINGLE result field, so a needle leaking into an
    # unrelated field (e.g. a raw [MM:SS] stamp in the summary) cannot
    # hide behind the whole-report haystack.
    summary = stage2.get("summary")
    for needle in expect.get("expect_summary_contains", []):
        if not isinstance(summary, str) or needle.lower() not in summary.lower():
            failures.append(f"summary missing {needle!r} (got {summary!r})")
    for needle in expect.get("expect_summary_not_contains", []):
        if isinstance(summary, str) and needle.lower() in summary.lower():
            failures.append(f"summary unexpectedly contains {needle!r}")
    body = stage2.get("body")
    for needle in expect.get("expect_body_contains", []):
        if not isinstance(body, str) or needle.lower() not in body.lower():
            failures.append(f"body missing {needle!r} (got {body!r})")
    transcript = whisper.get("transcript")
    if expect.get("expect_transcript_nonempty"):
        if not (isinstance(transcript, str) and transcript.strip()):
            failures.append(f"transcript expected non-empty, got {transcript!r}")
    for needle in expect.get("expect_transcript_contains", []):
        if not isinstance(transcript, str) or needle.lower() not in transcript.lower():
            failures.append(f"transcript missing {needle!r} (got {transcript!r})")
    tags = [str(tag).lower() for tag in (stage2.get("tags") or [])]
    for needle in expect.get("expect_tags_include", []):
        if needle.lower() not in tags:
            failures.append(f"tags missing {needle!r} (got {tags})")
    for needle in expect.get("expect_tags_exclude", []):
        if needle.lower() in tags:
            failures.append(f"tags unexpectedly contain {needle!r} (got {tags})")
    tasks = stage2.get("tasks")
    task_count = len(tasks) if isinstance(tasks, list) else None
    if "expect_tasks_min" in expect:
        if task_count is None or task_count < int(expect["expect_tasks_min"]):
            failures.append(f"tasks {task_count!r} below minimum {expect['expect_tasks_min']!r}")
    if "expect_tasks_max" in expect:
        if task_count is None or task_count > int(expect["expect_tasks_max"]):
            failures.append(f"tasks {task_count!r} above maximum {expect['expect_tasks_max']!r}")
    if "expect_stage2_attempts" in expect:
        actual = timings.get("stage2_attempts")
        if actual != expect["expect_stage2_attempts"]:
            failures.append(
                f"timings.stage2_attempts={actual!r}, "
                f"expected {expect['expect_stage2_attempts']!r}"
            )
    return not failures, failures


# ---------------------------------------------------------------------------
# Scoreboard
# ---------------------------------------------------------------------------


def _cell(value):
    """Scoreboard cell: JSON null/None renders as an em dash, never the
    string 'None' (LiteRT-LM rows carry null timings + 'n/a' source)."""
    return "—" if value is None else value


def summary_header(rows):
    """Prominent engine/model line for the run summary: taken from the
    first case result that carries one ('—' when no run reported yet)."""
    first = next((row.get("result") for row in rows if row.get("result")), {})
    engine = first.get("engine") or "—"
    model = first.get("model") or "—"
    return f"engine: {engine} | model: {model}"


def resolve_fixtures_file(fixtures_dir, suite):
    """Map a --suite name to its committed fixtures file."""
    return Path(fixtures_dir) / SUITE_FIXTURE_FILES[suite]


def scoreboard(rows):
    lines = [
        "| case | ok | assertions | wall_ms | prefill_ms | decode_ms | attempts | prefix_hit | prefix_src |",
        "| --- | --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for row in rows:
        timings = row.get("result", {}).get("timings") or {}
        lines.append(
            "| {id} | {ok} | {assertions} | {wall} | {prefill} | {decode} | {attempts} | {hit} | {src} |".format(
                id=row["id"],
                ok="✅" if row["ok"] else "❌",
                assertions="pass" if row["ok"] else "; ".join(row["failures"]),
                wall=_cell(row.get("result", {}).get("wall_ms")),
                prefill=_cell(timings.get("prefill_ms")),
                decode=_cell(timings.get("decode_ms")),
                attempts=_cell(timings.get("stage2_attempts")),
                hit=_cell(timings.get("prefix_cache_hit")),
                src=_cell(timings.get("prefix_cache_source")),
            )
        )
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Self-test (offline assertion-engine check)
# ---------------------------------------------------------------------------


def self_test():
    """Pure offline check: every assertion type fires on synthetic data."""
    good = {
        "run_id": "t1",
        "ok": True,
        "wall_ms": 4200,
        "stage2_output": {
            "title": "Bramble 0.9",
            "summary": "Arena regions cut latency.",
            "body": "Bramble released.",
            "tags": ["release"],
            "ai_discarded_image": False,
            "tasks": [{"title": "read migration guide", "due_label": "", "status": "upcoming"}],
        },
        "whisper": {"transcript": None, "audio": False},
        "timings": {
            "prefill_ms": 300,
            "decode_ms": 900,
            "prefix_cache_hit": True,
            "prefix_cache_source": "ram",
            "stage2_attempts": 1,
        },
    }
    cold = {"run_id": "t0", "timings": {"prefill_ms": 900}}
    ref = {"run_id": "t0ref", "ok": True, "stage2_output": {
        "title": "Water plants",
        "summary": "s",
        "tasks": [{"title": "water plants", "due_label": "", "status": "upcoming"}],
    }}
    matched = {"ok": True, "stage2_output": {
        "title": "Water plants",
        "summary": "s",
        "tasks": [{"title": "water plants", "due_label": "", "status": "upcoming"}],
    }}
    results = {"t0": cold, "t0ref": ref}
    # LiteRT-LM result shape: no llama.cpp timings at all — null prefix
    # fields + "n/a" source (the runner must render these cleanly).
    litert_result = {
        "run_id": "t2",
        "ok": True,
        "engine": "litert-lm",
        "model": "gemma-4-E2B-it.litertlm",
        "wall_ms": 9000,
        "stage2_output": {
            "title": "Bramble 0.9",
            "summary": "Arena regions cut latency.",
            "tags": ["release"],
            "ai_discarded_image": False,
            "tasks": [],
        },
        "whisper": {"transcript": None, "audio": False},
        "timings": {
            "prefix_cache_hit": None,
            "prefix_cache_source": "n/a",
            "stage2_attempts": 1,
        },
    }
    checks = [
        ({"id": "a", "expect": {"expect_contains": ["bramble"],
                                "expect_not_contains": ["the user"],
                                "expect_discarded": False}}, good, True),
        ({"id": "b", "expect": {"expect_contains": ["nope"]}}, good, False),
        ({"id": "c", "expect": {"expect_not_contains": ["bramble"]}}, good, False),
        ({"id": "d", "expect": {"expect_discarded": True}}, good, False),
        ({"id": "e", "expect": {"expect_prefix_cache_hit": True}}, good, True),
        ({"id": "f", "expect": {"expect_prefix_cache_hit": True}},
         {**good, "timings": {"prefill_ms": 300, "prefix_cache_hit": False}}, False),
        ({"id": "g", "expect": {"expect_prefill_lt_case": "t0"}}, good, True),
        ({"id": "h", "expect": {"expect_prefill_lt_case": "t0"}},
         {**good, "timings": {"prefill_ms": 1200, "prefix_cache_hit": True}}, False),
        ({"id": "i", "expect": {"expect_prefill_lt_case": "missing"}}, good, False),
        ({"id": "j", "expect": {}}, {"ok": False, "error": "boom"}, False),
        # Cold-seed expectation: prefix_cache_hit must be exactly false.
        ({"id": "k", "expect": {"expect_prefix_cache_hit": False}},
         {**good, "timings": {"prefill_ms": 900, "prefix_cache_hit": False}}, True),
        ({"id": "l", "expect": {"expect_prefix_cache_hit": False}},
         {**good, "timings": {"prefill_ms": 300, "prefix_cache_hit": True}}, False),
        # Output-parity across a process kill: stage2 title/summary/tasks
        # must equal the reference case exactly.
        ({"id": "m", "expect": {"expect_match_output_case": "t0ref"}}, matched, True),
        ({"id": "n", "expect": {"expect_match_output_case": "t0ref"}},
         {**matched, "stage2_output": {**matched["stage2_output"], "title": "Other"}}, False),
        ({"id": "o", "expect": {"expect_match_output_case": "missing"}}, matched, False),
        # LiteRT-LM shape: semantic assertions still fire on the shared
        # report text; llama-only fields are simply absent.
        ({"id": "p", "expect": {}}, litert_result, True),
        ({"id": "q", "expect": {"expect_contains": ["bramble"]}}, litert_result, True),
        ({"id": "r", "expect": {"expect_contains": ["nope"]}}, litert_result, False),
        ({"id": "s", "expect": {"expect_prefix_cache_hit": False}}, litert_result, False),
        # Field-scoped assertions: each reads one field, so a needle in an
        # unrelated field never satisfies it.
        ({"id": "t", "expect": {"expect_summary_contains": ["latency"]}}, good, True),
        ({"id": "u", "expect": {"expect_summary_contains": ["plants"]}}, good, False),
        ({"id": "v", "expect": {"expect_summary_not_contains": ["latency"]}}, good, False),
        ({"id": "w", "expect": {"expect_summary_not_contains": ["plants"]}}, good, True),
        ({"id": "x", "expect": {"expect_body_contains": ["bramble"]}}, good, True),
        ({"id": "y", "expect": {"expect_body_contains": ["latency"]}}, good, False),
        ({"id": "z", "expect": {"expect_transcript_nonempty": True}}, good, False),
        ({"id": "aa", "expect": {"expect_transcript_nonempty": True}},
         {**good, "whisper": {"transcript": "we cut p99 to 2.4ms", "audio": True}}, True),
        ({"id": "ab", "expect": {"expect_transcript_contains": ["2.4ms"]}},
         {**good, "whisper": {"transcript": "we cut p99 to 2.4ms", "audio": True}}, True),
        ({"id": "ac", "expect": {"expect_transcript_contains": ["9.9ms"]}},
         {**good, "whisper": {"transcript": "we cut p99 to 2.4ms", "audio": True}}, False),
        ({"id": "ad", "expect": {"expect_tags_include": ["release"]}}, good, True),
        ({"id": "ae", "expect": {"expect_tags_include": ["tape"]}}, good, False),
        ({"id": "af", "expect": {"expect_tags_exclude": ["meeting"]}}, good, True),
        ({"id": "ag", "expect": {"expect_tags_exclude": ["release"]}}, good, False),
        ({"id": "ah", "expect": {"expect_tasks_min": 1, "expect_tasks_max": 2}}, good, True),
        ({"id": "ai", "expect": {"expect_tasks_min": 2}}, good, False),
        ({"id": "aj", "expect": {"expect_tasks_max": 0}}, good, False),
        # Pre-LLM gate: a silence/noise recording must short-circuit
        # Stage 2 entirely (attempts 0), never a fabricated extraction.
        ({"id": "ak", "expect": {"expect_stage2_attempts": 0}}, good, False),
        ({"id": "al", "expect": {"expect_stage2_attempts": 1}}, good, True),
    ]
    failures = 0
    for case, result, want_ok in checks:
        ok, msgs = check_case(case, result, results)
        status = "pass" if ok == want_ok else "FAIL"
        if ok != want_ok:
            failures += 1
            print(f"  self-test {case['id']}: {status} (got ok={ok}, want {want_ok}) {msgs}")
        else:
            print(f"  self-test {case['id']}: {status}")
    # None/'n/a' rendering: a LiteRT-LM row must show em dashes for the
    # null timings and the literal "n/a" source — never the string
    # 'None' anywhere in the scoreboard.
    board = scoreboard([
        {"id": "litert-demo", "ok": True, "failures": [], "result": litert_result},
    ])
    if "None" in board or "| n/a |" not in board:
        failures += 1
        print(f"  self-test scoreboard: FAIL (None/'n/a' rendering)\n{board}")
    else:
        print("  self-test scoreboard: pass (None/'n/a' rendering)")
    # stage2_attempts rendering on BOTH engine rows (integer, never
    # 'None') and an em dash for a result that carries no attempts field.
    llama_board = scoreboard([
        {"id": "llama-demo", "ok": True, "failures": [], "result": good},
    ])
    absent_board = scoreboard([
        {"id": "absent-demo", "ok": True, "failures": [],
         "result": {**good, "timings": {"prefill_ms": 300}}},
    ])
    if "| 1 |" not in llama_board or "| 1 |" not in board or "None" in llama_board:
        failures += 1
        print(f"  self-test scoreboard: FAIL (stage2_attempts rendering)\n{llama_board}\n{board}")
    elif "—" not in absent_board or "None" in absent_board:
        failures += 1
        print(f"  self-test scoreboard: FAIL (absent stage2_attempts)\n{absent_board}")
    else:
        print("  self-test scoreboard: pass (stage2_attempts rendering)")
    print(summary_header([
        {"id": "litert-demo", "ok": True, "failures": [], "result": litert_result},
    ]))
    # --suite selection: all three suites resolve to their committed
    # fixtures files and carry cases.
    for suite in tuple(SUITE_FIXTURE_FILES):
        path = resolve_fixtures_file(FIXTURES_DIR, suite)
        cases = json.loads(path.read_text()).get("cases") or []
        if path.name != SUITE_FIXTURE_FILES[suite] or not cases:
            failures += 1
            print(f"  self-test suite {suite}: FAIL ({path})")
        else:
            print(f"  self-test suite {suite}: pass ({path.name}, {len(cases)} cases)")
    # Selective push: only the files a case references travel to the
    # device; a transcript resolves under fixtures/transcripts/ (the
    # committed layout) and an unknown name is reported as missing (the
    # runner fail-fasts with the exact remedy). The sentinel name can
    # never collide with a committed fixture, so the check stays
    # deterministic.
    sample_cases = [
        {"id": "a", "image": "bench_lockscreen.png"},
        {"id": "b", "transcript": "tape_meeting.txt"},
        {"id": "c", "transcript": "__missing_self_test_sentinel__.txt"},
    ]
    found, missing = collect_fixture_files(sample_cases, FIXTURES_DIR)
    found_names = [path.name for path in found]
    if found_names != ["bench_lockscreen.png", "tape_meeting.txt"] or missing != [
        ("transcript", "__missing_self_test_sentinel__.txt")
    ]:
        failures += 1
        print(f"  self-test selective push: FAIL ({found_names}, {missing})")
    else:
        print("  self-test selective push: pass")
    # Audio fixtures resolve from the fixtures root like images; a
    # synthetic WAV keeps this deterministic regardless of what a suite
    # commits.
    with tempfile.TemporaryDirectory() as tmp_dir:
        (Path(tmp_dir) / "bench_voice.wav").write_bytes(b"RIFF")
        audio_found, audio_missing = collect_fixture_files(
            [{"id": "d", "audio": "bench_voice.wav"}], tmp_dir
        )
    audio_names = [path.name for path in audio_found]
    if audio_names != ["bench_voice.wav"] or audio_missing:
        failures += 1
        print(f"  self-test audio collect: FAIL ({audio_names}, {audio_missing})")
    else:
        print("  self-test audio collect: pass")
    # Broadcast extras: JSON lists (tags, markers) forward comma-joined —
    # the receiver parses comma-separated extras, never a Python repr.
    extra_cases = [
        (["tape"], "tape"),
        (["00:14", "00:46"], "00:14,00:46"),
        ("tape", "tape"),
    ]
    extra_mismatches = 0
    for value, want in extra_cases:
        if format_extra_value(value) != want:
            extra_mismatches += 1
    if extra_mismatches:
        failures += 1
        print(f"  self-test extra formatting: FAIL ({extra_mismatches}/{len(extra_cases)} mismatched)")
    else:
        print("  self-test extra formatting: pass (lists comma-join)")
    # --case selection: a single ID, a comma-separated list, and an unknown
    # ID (the runner fail-fasts and names the suite's case IDs). Selection
    # keeps suite order, so a targeted re-run scores like a full sweep.
    filter_cases = [
        {"id": "tape_meeting", "transcript": "tape_meeting.txt"},
        {"id": "tape_general", "transcript": "tape_general.txt"},
        {"id": "tape_lecture", "transcript": "tape_lecture.txt"},
    ]
    single, unknown_single = select_cases(filter_cases, parse_case_filter(["tape_general"]))
    multi, unknown_multi = select_cases(
        filter_cases, parse_case_filter(["tape_lecture,tape_meeting"])
    )
    _, unknown_filter = select_cases(filter_cases, parse_case_filter(["nope"]))
    if ([case["id"] for case in single] != ["tape_general"] or unknown_single
            or [case["id"] for case in multi] != ["tape_meeting", "tape_lecture"]
            or unknown_multi or unknown_filter != ["nope"]):
        failures += 1
        print(f"  self-test case filter: FAIL ({single}, {multi}, {unknown_filter})")
    else:
        print("  self-test case filter: pass (single, comma-separated, unknown)")
    print(scoreboard([
        {"id": "demo", "ok": True, "failures": [], "result": good},
    ]))
    if failures:
        print(f"self-test: {failures} check(s) failed")
        return 1
    print("self-test: all checks passed")
    return 0


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Drive the debug-only DEBUG_CAPTURE harness over adb.",
    )
    parser.add_argument("--pkg", default=DEFAULT_PKG,
                        help=f"debug application id (default {DEFAULT_PKG})")
    parser.add_argument("--fixtures", default=str(FIXTURES_DIR),
                        help="fixtures directory containing the suite files "
                             "(fixtures.json / fixtures_litert.json / "
                             "fixtures_tape.json) and the transcripts/ dir")
    parser.add_argument("--model", default=None,
                        help="model override for every case without its own "
                             "`model` (catalog GGUF id, gemma4-e2b-experimental, "
                             "or an installed .litertlm bundle name)")
    parser.add_argument("--suite", choices=tuple(SUITE_FIXTURE_FILES), default="llama",
                        help="fixture suite: llama (fixtures.json, default), "
                             "litert (fixtures_litert.json — LiteRT-LM engine, "
                             "no llama.cpp prefix-cache assertions) or tape "
                             "(fixtures_tape.json — transcript-fed Map-Reduce)")
    parser.add_argument("--serial", default=None,
                        help="adb serial (default: the only attached device)")
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT_S,
                        help=f"per-case result wait in seconds (default {DEFAULT_TIMEOUT_S:.0f})")
    parser.add_argument("--out", default=None,
                        help="output directory (default runs/<timestamp>)")
    parser.add_argument("--case", action="append", default=None, metavar="IDS",
                        help="run only these case IDs (repeat the flag or pass "
                             "comma-separated IDs, e.g. --case tape_meeting,tape_general)")
    parser.add_argument("--self-test", action="store_true",
                        help="run the offline assertion self-test and exit")
    args = parser.parse_args(argv)

    if args.self_test:
        return self_test()

    fixtures_dir = Path(args.fixtures)
    fixtures_file = resolve_fixtures_file(fixtures_dir, args.suite)
    if not fixtures_file.is_file():
        print(f"error: fixtures file not found: {fixtures_file}", file=sys.stderr)
        return 2
    all_cases = json.loads(fixtures_file.read_text()).get("cases") or []
    if not all_cases:
        print(f"error: no cases in {fixtures_file}", file=sys.stderr)
        return 2

    # --case selection: filter the suite before anything travels, so a
    # targeted re-run pushes only its fixtures. An unknown ID is a
    # fail-fast that names the suite's real case IDs.
    requested = parse_case_filter(args.case)
    cases, unknown = select_cases(all_cases, requested)
    if unknown:
        available = ", ".join(str(case.get("id")) for case in all_cases)
        print(f"error: unknown case id(s): {', '.join(repr(name) for name in unknown)}",
              file=sys.stderr)
        print(f"error: {args.suite} suite cases: {available}", file=sys.stderr)
        return 2
    if not cases:
        print("error: --case selection matched no case", file=sys.stderr)
        return 2

    # Selective push: only the files this suite references travel to the
    # device. A missing fixture is a fail-fast with the exact remedy —
    # never a broadcast that times out on an absent file.
    files, missing = collect_fixture_files(cases, args.fixtures)
    if missing:
        for kind, name in missing:
            print(f"error: missing {kind} fixture {name!r} (looked in {args.fixtures})",
                  file=sys.stderr)
        print("error: commit the fixture under tools/device_bench/fixtures/ "
              "(transcripts under fixtures/transcripts/)", file=sys.stderr)
        return 2

    devices = attached_devices()
    if not devices:
        print("error: no adb device attached (adb devices is empty) — "
              "connect a device and re-run", file=sys.stderr)
        return 2
    serial = args.serial or devices[0]
    if args.serial and args.serial not in devices:
        print(f"error: serial {args.serial!r} not attached", file=sys.stderr)
        return 2

    try:
        pushed = push_fixtures(serial, args.pkg, files)
        print(f"pushed {len(pushed)} fixture file(s): {', '.join(pushed)}")
        clear_results(serial, args.pkg)
    except (RuntimeError, subprocess.TimeoutExpired, OSError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2

    out_dir = Path(args.out) if args.out else RUNS_ROOT / datetime.now().strftime("%Y%m%d-%H%M%S")
    out_dir.mkdir(parents=True, exist_ok=True)

    rows = []
    results_by_id = {}
    for case in cases:
        run_id = case["id"]
        # Per-case wait: a tape Map-Reduce sweep needs far longer than a
        # single-shot note case (timeout_s wins over --timeout).
        case_timeout = float(case.get("timeout_s", args.timeout))
        try:
            if case.get("force_stop_before"):
                force_stop(serial, args.pkg)
            broadcast_case(serial, args.pkg, case, args.model)
            remote = wait_for_result(serial, args.pkg, run_id, case_timeout)
            if remote is None:
                rows.append({
                    "id": run_id, "ok": False,
                    "failures": [f"no result within {case_timeout:.0f}s"],
                    "result": {},
                })
                continue
            local = out_dir / f"{run_id}.json"
            if not pull_result(serial, args.pkg, remote, local):
                rows.append({"id": run_id, "ok": False,
                             "failures": ["adb pull failed"], "result": {}})
                continue
            result = json.loads(local.read_text())
        except (subprocess.TimeoutExpired, OSError, json.JSONDecodeError) as exc:
            rows.append({"id": run_id, "ok": False,
                         "failures": [f"adb/JSON failure: {exc}"], "result": {}})
            continue
        results_by_id[run_id] = result
        ok, failures = check_case(case, result, results_by_id)
        rows.append({"id": run_id, "ok": ok, "failures": failures, "result": result})

    print()
    print(summary_header(rows))
    print(scoreboard(rows))
    print(f"\nresults pulled to {out_dir}")
    failed = [row for row in rows if not row["ok"]]
    if failed:
        print(f"{len(failed)} of {len(rows)} case(s) failed")
        return 1
    print(f"all {len(rows)} case(s) passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())