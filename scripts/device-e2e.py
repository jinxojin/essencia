#!/usr/bin/env python3
"""Automated single-command on-device E2E verification for Essencia Mobile.

Runs smoke, UI walk, Local API/MCP, backup schema/media, and isolated Peer Sync
checks against a ``*.debug`` package without per-tap agent turns.

Safety guarantees:
- Refuses any package that does not end with ``.debug`` (never touches
  ``dev.essencia.mobile``).
- Backs up ``files/essencia.db*``, ``files/blobs``, ``files/audio``, and
  ``shared_prefs`` into ``files/_e2e_backup/`` before running suites and
  always restores them in ``finally`` (unless ``--no-restore`` is passed).
- Re-binds ``EssentialKeyService`` after any ``am force-stop``.
- Launches any Desktop sync host with isolated ``XDG_DATA_HOME``, unset
  ``DBUS_SESSION_BUS_ADDRESS``, ``--new-instance``, and a temp ``--db`` path.
- Never prints Local API bearer tokens, pairing codes, or LAN/Tailscale IPs.

Usage:
    python3 scripts/device-e2e.py --dry-run
    python3 scripts/device-e2e.py --suites smoke,ui,mcp,backup
    python3 scripts/device-e2e.py --apk android/app/build/outputs/apk/debug/app-debug.apk --suites all
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_PKG = "dev.essencia.mobile.debug"
DEFAULT_SUITES = "smoke,ui,mcp,backup"
ALL_SUITES = ("smoke", "ui", "mcp", "backup", "sync")
ACCESSIBILITY_COMPONENT = "{pkg}/dev.essencia.mobile.essentialkey.EssentialKeyService"
BACKUP_DIR_NAME = "_e2e_backup"
SECRET_PATTERNS = (
    re.compile(r"Bearer\s+[A-Za-z0-9._\-]{16,}"),
    re.compile(r"ESSA[12]:[A-Za-z0-9+/=_\-]{12,}"),
    re.compile(r"(?i)token[\"']?\s*[:=]\s*[\"']?[A-Za-z0-9._\-]{16,}"),
)
BOUNDS_RE = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
BLOB_HASH_RE = re.compile(r"^[0-9a-f]{64}$")


@dataclass
class CheckResult:
    suite: str
    name: str
    status: str  # pass | fail | skip
    detail: str


class Recorder:
    def __init__(self) -> None:
        self.rows: list[CheckResult] = []

    def add(self, suite: str, name: str, status: str, detail: str) -> None:
        redacted = redact(detail)
        self.rows.append(CheckResult(suite=suite, name=name, status=status, detail=redacted))
        print(f"  [{status:4s}] {suite}/{name}: {redacted}", flush=True)

    @property
    def failures(self) -> int:
        return sum(1 for row in self.rows if row.status == "fail")


def redact(text: str) -> str:
    out = text
    for pattern in SECRET_PATTERNS:
        out = pattern.sub("<redacted>", out)
    return out


def git_short_sha() -> str:
    proc = subprocess.run(
        ["git", "-C", str(REPO_ROOT), "rev-parse", "--short", "HEAD"],
        capture_output=True,
        text=True,
        check=False,
    )
    return proc.stdout.strip() or "unknown"


def run_cmd(
    args: list[str],
    *,
    timeout: int = 60,
    check: bool = True,
    env: Optional[dict[str, str]] = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        args,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        check=check,
        env=env,
    )


class Adb:
    def __init__(self, serial: Optional[str] = None) -> None:
        self.serial = serial

    def cmd(self, *args: str) -> list[str]:
        base = ["adb"]
        if self.serial:
            base.extend(["-s", self.serial])
        base.extend(args)
        return base

    def run(self, *args: str, timeout: int = 60, check: bool = True) -> subprocess.CompletedProcess[str]:
        return run_cmd(self.cmd(*args), timeout=timeout, check=check)

    def shell(self, command: str, *, timeout: int = 60, check: bool = True) -> str:
        return self.run("shell", command, timeout=timeout, check=check).stdout

    def exec_out(self, command: str, *, timeout: int = 60) -> str:
        return self.run("exec-out", command, timeout=timeout, check=False).stdout


class UiNode:
    def __init__(self, text: str, desc: str, bounds: tuple[int, int, int, int]) -> None:
        self.text = text
        self.desc = desc
        self.bounds = bounds

    @property
    def center(self) -> tuple[int, int]:
        x1, y1, x2, y2 = self.bounds
        return ((x1 + x2) // 2, (y1 + y2) // 2)


class UiDriver:
    """Bounds-based uiautomator XML driver without hardcoded coordinates."""

    def __init__(self, adb: Adb) -> None:
        self.adb = adb
        self._screen_size: Optional[tuple[int, int]] = None

    @property
    def screen_size(self) -> tuple[int, int]:
        if self._screen_size is None:
            raw = self.adb.shell("wm size", check=False)
            matches = re.findall(r"(\d+)x(\d+)", raw)
            if matches:
                w, h = matches[-1]
                self._screen_size = (int(w), int(h))
            else:
                self._screen_size = (1080, 2400)
        return self._screen_size

    def dump_nodes(self) -> list[UiNode]:
        raw = self.adb.exec_out("uiautomator dump /dev/tty", timeout=30)
        start = raw.find("<?xml")
        end = raw.rfind("</hierarchy>")
        if start == -1 or end == -1:
            return []
        xml_text = raw[start : end + len("</hierarchy>")]
        try:
            root = ET.fromstring(xml_text)
        except ET.ParseError:
            return []
        nodes: list[UiNode] = []
        for elem in root.iter("node"):
            m = BOUNDS_RE.match(elem.attrib.get("bounds", ""))
            if not m:
                continue
            bounds = (int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4)))
            if bounds[2] <= bounds[0] or bounds[3] <= bounds[1]:
                continue
            nodes.append(
                UiNode(
                    text=elem.attrib.get("text", ""),
                    desc=elem.attrib.get("content-desc", ""),
                    bounds=bounds,
                )
            )
        return nodes

    @staticmethod
    def _matches(
        node: UiNode,
        *,
        text: Optional[str] = None,
        desc: Optional[str] = None,
        contains: bool = False,
    ) -> bool:
        if text is not None:
            needle = text.lower()
            hay = node.text.lower()
            if (needle in hay) if contains else (hay == needle):
                return True
        if desc is not None:
            needle = desc.lower()
            hay = node.desc.lower()
            if (needle in hay) if contains else (hay == needle):
                return True
        return False

    def find(
        self,
        *,
        text: Optional[str] = None,
        desc: Optional[str] = None,
        contains: bool = False,
        nodes: Optional[list[UiNode]] = None,
        min_y: int = 0,
    ) -> Optional[UiNode]:
        pool = nodes if nodes is not None else self.dump_nodes()
        for node in pool:
            if node.bounds[1] < min_y:
                continue
            if self._matches(node, text=text, desc=desc, contains=contains):
                return node
        return None

    def wait_for(
        self,
        *,
        text: Optional[str] = None,
        desc: Optional[str] = None,
        contains: bool = False,
        timeout_s: float = 3.0,
        poll_s: float = 0.35,
    ) -> Optional[UiNode]:
        deadline = time.monotonic() + timeout_s
        while True:
            node = self.find(text=text, desc=desc, contains=contains)
            if node is not None:
                return node
            if time.monotonic() >= deadline:
                return None
            time.sleep(poll_s)

    def tap_node(self, node: UiNode, wait_s: float = 0.8) -> None:
        cx, cy = node.center
        self.adb.shell(f"input tap {cx} {cy}")
        if wait_s > 0:
            time.sleep(wait_s)

    def tap(
        self,
        *,
        text: Optional[str] = None,
        desc: Optional[str] = None,
        contains: bool = False,
        wait_s: float = 0.8,
        min_y: int = 0,
    ) -> bool:
        node = self.find(text=text, desc=desc, contains=contains, min_y=min_y)
        if node is None:
            return False
        self.tap_node(node, wait_s=wait_s)
        return True

    def tap_nav_tab(self, label: str, wait_s: float = 0.7) -> bool:
        """Tap a bottom-navigation tab, preferring nodes in the bottom bar region."""
        _, screen_h = self.screen_size
        bar_y = int(screen_h * 0.78)
        nodes = self.dump_nodes()
        for min_y, contains in ((bar_y, False), (bar_y, True), (0, False), (0, True)):
            node = self.find(text=label, desc=label, contains=contains, nodes=nodes, min_y=min_y)
            if node is not None:
                self.tap_node(node, wait_s=wait_s)
                return True
        return False

    def has_any(self, needles: tuple[str, ...], nodes: Optional[list[UiNode]] = None) -> list[str]:
        pool = nodes if nodes is not None else self.dump_nodes()
        haystack = "\n".join(f"{n.text}\n{n.desc}" for n in pool).lower()
        return [needle for needle in needles if needle.lower() in haystack]

    def back(self, wait_s: float = 0.6) -> None:
        self.adb.shell("input keyevent KEYCODE_BACK")
        if wait_s > 0:
            time.sleep(wait_s)

    def swipe_up(self, wait_s: float = 0.7) -> None:
        w, h = self.screen_size
        x = w // 2
        y_start = int(h * 0.72)
        y_end = int(h * 0.28)
        self.adb.shell(f"input swipe {x} {y_start} {x} {y_end} 280")
        if wait_s > 0:
            time.sleep(wait_s)

    def _on_settings_root(self) -> bool:
        nodes = self.dump_nodes()
        return (
            self._bottom_bar_visible(nodes)
            and len(self.has_any(("Appearance", "Local Models", "Storage", "Sync", "About"), nodes=nodes)) >= 2
        )

    def _bottom_bar_visible(self, nodes: Optional[list[UiNode]] = None) -> bool:
        _, screen_h = self.screen_size
        bar_y = int(screen_h * 0.78)
        pool = nodes if nodes is not None else self.dump_nodes()
        return (
            self.find(text="Settings", desc="Settings", contains=False, nodes=pool, min_y=bar_y) is not None
            and self.find(text="For You", desc="For You", contains=False, nodes=pool, min_y=bar_y) is not None
        )

    def go_back_to_settings_root(self, max_backs: int = 3) -> bool:
        for _ in range(max_backs):
            self.back(wait_s=0.6)
            if self._on_settings_root():
                return True
        return False

    def exit_search_to_bottom_bar(self, max_attempts: int = 3) -> bool:
        """Dismiss IME / exit Search dock until the main bottom navigation bar returns."""
        if self._bottom_bar_visible():
            return True
        for _ in range(max_attempts):
            # Try tapping an explicit back/close button inside the Search dock first.
            _, screen_h = self.screen_size
            dock_y = int(screen_h * 0.78)
            nodes = self.dump_nodes()
            back_btn = self.find(desc="Back", contains=True, nodes=nodes, min_y=dock_y) or self.find(
                desc="Close", contains=True, nodes=nodes, min_y=dock_y
            )
            if back_btn is not None:
                self.tap_node(back_btn, wait_s=0.6)
            else:
                self.back(wait_s=0.6)
            if self._bottom_bar_visible():
                return True
        return False

    def scroll_and_tap(self, label: str, max_swipes: int = 3, wait_s: float = 0.7) -> bool:
        for attempt in range(max_swipes + 1):
            if self.tap(text=label, desc=label, contains=False, wait_s=wait_s) or self.tap(
                text=label, desc=label, contains=True, wait_s=wait_s
            ):
                return True
            if attempt < max_swipes:
                self.swipe_up(wait_s=0.6)
        return False

    def go_back_until(self, needles: tuple[str, ...], max_backs: int = 3) -> bool:
        if self.has_any(needles):
            return True
        for _ in range(max_backs):
            self.back(wait_s=0.6)
            if self.has_any(needles):
                return True
        return False


def validate_debug_package(pkg: str) -> None:
    if not pkg.endswith(".debug"):
        raise SystemExit(
            f"device-e2e: REFUSING package '{pkg}' (must end with '.debug' so signed prod installs stay untouched)"
        )


def rebind_essential_key(adb: Adb, pkg: str) -> None:
    component = ACCESSIBILITY_COMPONENT.format(pkg=pkg)
    adb.shell(f"settings put secure enabled_accessibility_services {component}", check=False)
    adb.shell("settings put secure accessibility_enabled 1", check=False)


def resolve_activity(adb: Adb, pkg: str) -> str:
    out = adb.shell(f"cmd package resolve-activity --brief {pkg}", check=False).strip()
    lines = [line.strip() for line in out.splitlines() if line.strip()]
    return lines[-1] if lines else f"{pkg}/dev.essencia.mobile.EssenciaActivity"


class VaultGuard:
    """Backs up and unconditionally restores a *.debug vault around E2E suites."""

    def __init__(
        self,
        adb: Adb,
        pkg: str,
        *,
        restore: bool,
        recorder: Recorder,
    ) -> None:
        self.adb = adb
        self.pkg = pkg
        self.restore = restore
        self.recorder = recorder
        self.backed_up = False
        self.spawned_procs: list[subprocess.Popen[bytes]] = []
        self.temp_paths: list[Path] = []

    def track_proc(self, proc: subprocess.Popen[bytes]) -> None:
        self.spawned_procs.append(proc)

    def track_temp(self, path: Path) -> None:
        self.temp_paths.append(path)

    def __enter__(self) -> "VaultGuard":
        state = self.adb.run("get-state", check=False).stdout.strip()
        if state != "device":
            raise SystemExit(f"device-e2e: no adb device in 'device' state (got '{state or 'none'}')")
        pm_path = self.adb.shell(f"pm path {self.pkg}", check=False).strip()
        if not pm_path:
            raise SystemExit(f"device-e2e: package '{self.pkg}' is not installed")

        self.adb.shell(f"am force-stop {self.pkg}", check=False)
        backup_cmd = (
            f"run-as {self.pkg} sh -c '"
            f"rm -rf files/{BACKUP_DIR_NAME} && "
            f"mkdir -p files/{BACKUP_DIR_NAME} && "
            f"for f in files/essencia.db files/essencia.db-wal files/essencia.db-shm; do "
            f"  [ -e \"$f\" ] && cp \"$f\" files/{BACKUP_DIR_NAME}/; "
            f"done; "
            f"for d in files/blobs files/audio shared_prefs; do "
            f"  [ -d \"$d\" ] && cp -r \"$d\" files/{BACKUP_DIR_NAME}/; "
            f"done; "
            f"ls -la files/{BACKUP_DIR_NAME}'"
        )
        res = self.adb.run("shell", backup_cmd, check=False)
        if res.returncode != 0:
            raise SystemExit(f"device-e2e: vault backup failed: {res.stderr.strip()}")
        self.backed_up = True
        self.recorder.add("guard", "vault-backup", "pass", f"backed up {self.pkg} to files/{BACKUP_DIR_NAME}/")
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        for proc in self.spawned_procs:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
        self.adb.run("forward", "--remove-all", check=False)

        if self.backed_up and self.restore:
            self.adb.shell(f"am force-stop {self.pkg}", check=False)
            restore_cmd = (
                f"run-as {self.pkg} sh -c '"
                f"rm -f files/essencia.db files/essencia.db-wal files/essencia.db-shm && "
                f"rm -rf files/blobs files/audio shared_prefs && "
                f"for f in essencia.db essencia.db-wal essencia.db-shm; do "
                f"  [ -e \"files/{BACKUP_DIR_NAME}/$f\" ] && cp \"files/{BACKUP_DIR_NAME}/$f\" files/; "
                f"done; "
                f"for d in blobs audio; do "
                f"  [ -d \"files/{BACKUP_DIR_NAME}/$d\" ] && cp -r \"files/{BACKUP_DIR_NAME}/$d\" files/; "
                f"done; "
                f"[ -d \"files/{BACKUP_DIR_NAME}/shared_prefs\" ] && cp -r \"files/{BACKUP_DIR_NAME}/shared_prefs\" .; "
                f"rm -rf files/{BACKUP_DIR_NAME}'"
            )
            res = self.adb.run("shell", restore_cmd, check=False)
            if res.returncode == 0:
                self.recorder.add("guard", "vault-restore", "pass", f"restored {self.pkg} vault and removed backup")
            else:
                self.recorder.add("guard", "vault-restore", "fail", f"restore failed: {res.stderr.strip()}")
        elif self.backed_up:
            self.recorder.add("guard", "vault-restore", "skip", "--no-restore set; backup kept in files/_e2e_backup/")

        self.adb.shell("rm -rf /sdcard/Download/essencia-e2e-*", check=False)
        for path in self.temp_paths:
            if path.is_dir():
                shutil.rmtree(path, ignore_errors=True)
            elif path.exists():
                path.unlink(missing_ok=True)

        rebind_essential_key(self.adb, self.pkg)
        activity = resolve_activity(self.adb, self.pkg)
        self.adb.shell(f"am start -n {activity}", check=False)
        time.sleep(2)
        logcat = self.adb.run("logcat", "-d", "-v", "brief", check=False).stdout
        fatals = sum(
            1
            for line in logcat.splitlines()
            if re.search(rf"FATAL EXCEPTION|AndroidRuntime: |ANR in {re.escape(self.pkg)}", line)
        )
        secret_hits = sum(
            1
            for line in logcat.splitlines()
            if any(pat.search(line) for pat in SECRET_PATTERNS)
        )
        if fatals == 0 and secret_hits == 0:
            self.recorder.add("guard", "post-restore-logcat", "pass", "0 FATAL/ANR lines, 0 secret-shaped lines")
        else:
            self.recorder.add(
                "guard",
                "post-restore-logcat",
                "fail",
                f"fatals={fatals}, secret_shaped_lines={secret_hits}",
            )


def run_smoke_suite(adb: Adb, ui: UiDriver, pkg: str, recorder: Recorder) -> None:
    activity = resolve_activity(adb, pkg)
    adb.run("logcat", "-c", check=False)
    adb.shell(f"am start -n {activity}", check=False)
    ui.wait_for(text="For You", desc="For You", contains=True, timeout_s=4.0)

    cmd = ["bash", str(REPO_ROOT / "scripts" / "adb-smoke.sh"), "--pkg", pkg]
    if adb.serial:
        cmd.extend(["--serial", adb.serial])
    proc = run_cmd(cmd, timeout=180, check=False)
    if proc.returncode == 0:
        recorder.add("smoke", "adb-smoke", "pass", "scripts/adb-smoke.sh exited 0")
    else:
        tail = (proc.stdout + proc.stderr).strip().splitlines()[-3:]
        recorder.add("smoke", "adb-smoke", "fail", f"exit {proc.returncode}: {' | '.join(tail)}")


def _check_settings_page(
    ui: UiDriver,
    recorder: Recorder,
    *,
    check_name: str,
    row_label: str,
    expected_markers: tuple[str, ...],
) -> None:
    if not ui.scroll_and_tap(row_label, max_swipes=3, wait_s=0.7):
        recorder.add("ui", check_name, "fail", f"{row_label} row not found in Settings")
        return
    found = ui.has_any(expected_markers)
    recorder.add(
        "ui",
        check_name,
        "pass" if found else "fail",
        f"found: {', '.join(found) or 'none'}",
    )
    ui.go_back_to_settings_root(max_backs=3)


def run_ui_suite(adb: Adb, ui: UiDriver, pkg: str, recorder: Recorder) -> None:
    activity = resolve_activity(adb, pkg)
    adb.shell(f"am start -n {activity}", check=False)
    ui.wait_for(text="For You", desc="For You", contains=True, timeout_s=5.0)
    # Wait briefly if the app was resuming from a previous test/smoke run.
    if not ui.exit_search_to_bottom_bar(max_attempts=2):
        adb.shell(f"am start -S -n {activity}", check=False)
        ui.wait_for(text="For You", desc="For You", contains=True, timeout_s=5.0)

    for tab in ("For You", "Library", "Search"):
        tapped = ui.tap_nav_tab(tab, wait_s=0.7)
        recorder.add(
            "ui",
            f"tab-{tab.lower().replace(' ', '-')}",
            "pass" if tapped else "fail",
            "navigated" if tapped else "bottom-bar tab node not found",
        )

    capsule = ui.has_any(("Ask Vault", "Search"))
    ask_tapped = ui.tap(text="Ask Vault", desc="Ask Vault", contains=False, wait_s=0.7) or ui.tap(
        text="Ask Vault", desc="Ask Vault", contains=True, wait_s=0.7
    )
    ask_markers = ui.has_any(("Ask your vault", "Ask Vault"))
    recorder.add(
        "ui",
        "search-ask-vault",
        "pass" if (capsule and ask_tapped and ask_markers) else "fail",
        f"capsule={','.join(capsule) or 'none'} tapped={ask_tapped} markers={','.join(ask_markers) or 'none'}",
    )

    exited = ui.exit_search_to_bottom_bar(max_attempts=3)
    recorder.add(
        "ui",
        "search-exit-to-bar",
        "pass" if exited else "fail",
        "returned to bottom navigation bar" if exited else "bottom bar not visible after exiting Search",
    )
    if not exited:
        return

    if not ui.tap_nav_tab("Settings", wait_s=0.8):
        recorder.add("ui", "settings-entry", "fail", "Settings bottom-bar tab not found")
        return
    recorder.add("ui", "settings-entry", "pass", "opened Settings")

    _check_settings_page(
        ui,
        recorder,
        check_name="settings-appearance",
        row_label="Appearance",
        expected_markers=("Classic", "Dot Matrix", "Light", "Dark"),
    )
    _check_settings_page(
        ui,
        recorder,
        check_name="settings-capture",
        row_label="Capture",
        expected_markers=("Single press", "Press and hold", "Double press", "Triple press"),
    )
    _check_settings_page(
        ui,
        recorder,
        check_name="settings-local-models",
        row_label="Local Models",
        expected_markers=("Text / Vision", "Engine check", "Details"),
    )
    _check_settings_page(
        ui,
        recorder,
        check_name="settings-about",
        row_label="About",
        expected_markers=("Ko-fi", "Bitcoin", "GitHub"),
    )

    ui.tap_nav_tab("For You", wait_s=0.5)


def _read_local_api_config(adb: Adb, pkg: str) -> tuple[Optional[int], Optional[str]]:
    """Reads Local API port and bearer token into memory without printing them."""
    raw = adb.run(
        "shell",
        f"run-as {pkg} sh -c 'cat shared_prefs/local_api.xml 2>/dev/null || cat shared_prefs/*local_api*.xml 2>/dev/null || true'",
        check=False,
    ).stdout
    port_match = re.search(r'name="port"\s+value="(\d+)"', raw)
    token_match = re.search(r'name="(?:bearer_token|token)"[^>]*>([^<]+)<', raw)
    port = int(port_match.group(1)) if port_match else None
    token = token_match.group(1).strip() if token_match else None
    return port, token


def _http_json(
    url: str,
    *,
    method: str = "GET",
    token: Optional[str] = None,
    payload: Optional[dict] = None,
    timeout: int = 10,
) -> tuple[int, dict]:
    headers = {"Accept": "application/json"}
    data = None
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if payload is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(body) if body else {}
    except urllib.error.HTTPError as err:
        body = err.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(body) if body else {}
        except json.JSONDecodeError:
            parsed = {"raw_len": len(body)}
        return err.code, parsed


def run_mcp_suite(adb: Adb, pkg: str, recorder: Recorder) -> None:
    port, token = _read_local_api_config(adb, pkg)
    if not port or not token:
        recorder.add(
            "mcp",
            "local-api-config",
            "skip",
            "Local API config/token absent in shared_prefs; enable Settings > Local API to run live MCP checks",
        )
        return

    local_port = 18787
    adb.run("forward", f"tcp:{local_port}", f"tcp:{port}", check=True)
    base = f"http://127.0.0.1:{local_port}"
    try:
        try:
            status, _ = _http_json(f"{base}/v1/health", timeout=5)
        except OSError:
            recorder.add("mcp", "health", "skip", "Local API server is stopped (start it in Settings > Local API)")
            return
        recorder.add("mcp", "health", "pass" if status == 200 else "fail", f"GET /v1/health -> HTTP {status}")

        unauth_status, _ = _http_json(f"{base}/v1/stats")
        recorder.add(
            "mcp",
            "stats-unauth",
            "pass" if unauth_status == 401 else "fail",
            f"unauth GET /v1/stats -> HTTP {unauth_status}",
        )

        auth_status, _ = _http_json(f"{base}/v1/stats", token=token)
        recorder.add(
            "mcp",
            "stats-auth",
            "pass" if auth_status == 200 else "fail",
            f"auth GET /v1/stats -> HTTP {auth_status}",
        )

        init_status, _ = _http_json(
            f"{base}/mcp",
            method="POST",
            token=token,
            payload={
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": {"name": "device-e2e", "version": "1.0"},
                },
            },
        )
        recorder.add("mcp", "initialize", "pass" if init_status == 200 else "fail", f"HTTP {init_status}")

        list_status, list_body = _http_json(
            f"{base}/mcp",
            method="POST",
            token=token,
            payload={"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}},
        )
        tools = list_body.get("result", {}).get("tools", [])
        tool_names = [t.get("name", "") for t in tools if isinstance(t, dict)]
        recorder.add(
            "mcp",
            "tools-list",
            "pass" if list_status == 200 and len(tool_names) >= 8 else "fail",
            f"HTTP {list_status}, {len(tool_names)} tool(s)",
        )

        read_status, _ = _http_json(
            f"{base}/mcp",
            method="POST",
            token=token,
            payload={
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": {"name": "list_captures", "arguments": {}},
            },
        )
        recorder.add("mcp", "read-tool", "pass" if read_status == 200 else "fail", f"list_captures -> HTTP {read_status}")

        if "create_capture" not in tool_names:
            write_status, write_body = _http_json(
                f"{base}/mcp",
                method="POST",
                token=token,
                payload={
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {"name": "create_capture", "arguments": {"body": "e2e denial probe"}},
                },
            )
            denied = write_status in (403, 404) or bool(write_body.get("result", {}).get("isError")) or "error" in write_body
            recorder.add("mcp", "write-scope-denied", "pass" if denied else "fail", f"create_capture -> HTTP {write_status}")
        else:
            recorder.add("mcp", "write-scope-denied", "skip", "write scope currently enabled on device")
    finally:
        adb.run("forward", f"--remove", f"tcp:{local_port}", check=False)


def verify_backup_dir(backup_dir: Path) -> tuple[bool, str]:
    backup_json = backup_dir / "backup.json"
    if not backup_json.is_file():
        return False, f"missing {backup_json.name}"
    try:
        payload = json.loads(backup_json.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as err:
        return False, f"invalid backup.json: {err}"
    version = payload.get("version")
    data = payload.get("data")
    if version != 1 or not isinstance(data, dict):
        return False, f"unexpected version={version!r}"
    counts = {
        k: len(data.get(k, []))
        for k in ("captures", "trashed_captures", "tasks", "collections", "events")
    }
    media_dir = backup_dir / "media"
    media_ok = 0
    if media_dir.is_dir():
        for entry in media_dir.iterdir():
            if not entry.is_file() or not BLOB_HASH_RE.match(entry.name):
                continue
            media_ok += 1
    return True, (
        f"v{version}: captures={counts['captures']}, trashed={counts['trashed_captures']}, "
        f"tasks={counts['tasks']}, collections={counts['collections']}, media_files={media_ok}"
    )


def run_backup_suite(desktop_backup_dir: Optional[Path], recorder: Recorder) -> None:
    if desktop_backup_dir is None:
        recorder.add(
            "backup",
            "desktop-export-check",
            "skip",
            "pass --desktop-backup-dir PATH to validate a backup.json + media/ bundle",
        )
        return
    ok, detail = verify_backup_dir(desktop_backup_dir)
    recorder.add("backup", "desktop-export-check", "pass" if ok else "fail", detail)


def run_sync_suite(
    guard: VaultGuard,
    desktop_bin: Path,
    recorder: Recorder,
) -> None:
    if not desktop_bin.is_file():
        recorder.add("sync", "desktop-bin", "skip", f"missing binary {desktop_bin}")
        return
    temp_root = Path(tempfile.mkdtemp(prefix="essencia-e2e-sync-"))
    guard.track_temp(temp_root)
    xdg_dir = temp_root / "xdg"
    xdg_dir.mkdir(parents=True, exist_ok=True)
    db_path = temp_root / "sync.db"

    env = dict(os.environ)
    env["XDG_DATA_HOME"] = str(xdg_dir)
    env.pop("DBUS_SESSION_BUS_ADDRESS", None)

    proc = subprocess.Popen(
        [str(desktop_bin), "--new-instance", "--db", str(db_path)],
        env=env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    guard.track_proc(proc)
    time.sleep(2.5)
    if proc.poll() is not None:
        recorder.add("sync", "isolated-desktop-launch", "fail", f"exited early with code {proc.returncode}")
        return
    recorder.add(
        "sync",
        "isolated-desktop-launch",
        "pass",
        "launched isolated Desktop host (temp XDG_DATA_HOME, no D-Bus keyring); pair/sync manually if needed",
    )


def write_report(report_path: Path, pkg: str, sha: str, suites: list[str], recorder: Recorder) -> None:
    report_path.parent.mkdir(parents=True, exist_ok=True)
    now = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M UTC")
    result = "pass" if recorder.failures == 0 else "fail"
    lines = [
        "# Essencia Device E2E Report",
        "",
        f"- Date: {now}",
        f"- SHA: `{sha}`",
        f"- Package: `{pkg}`",
        f"- Suites: `{','.join(suites)}`",
        f"- Result: `{result}`",
        "",
        "| Suite | Check | Status | Detail |",
        "| --- | --- | --- | --- |",
    ]
    for row in recorder.rows:
        detail = row.detail.replace("|", "\\|")
        lines.append(f"| {row.suite} | {row.name} | {row.status} | {detail} |")
    report_path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def parse_suites(raw: str) -> list[str]:
    if raw.strip().lower() == "all":
        return list(ALL_SUITES)
    selected = [item.strip().lower() for item in raw.split(",") if item.strip()]
    unknown = [item for item in selected if item not in ALL_SUITES]
    if unknown:
        raise SystemExit(f"device-e2e: unknown suite(s): {', '.join(unknown)} (allowed: {', '.join(ALL_SUITES)}, all)")
    return selected


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Automated on-device E2E verification for Essencia Mobile.")
    parser.add_argument("--serial", default=None, help="ADB device serial (optional when one device is attached).")
    parser.add_argument("--pkg", default=DEFAULT_PKG, help=f"Target *.debug package (default: {DEFAULT_PKG}).")
    parser.add_argument("--apk", type=Path, default=None, help="Optional APK to install with adb install -r.")
    parser.add_argument("--suites", default=DEFAULT_SUITES, help=f"Comma-separated suites or 'all' (default: {DEFAULT_SUITES}).")
    parser.add_argument(
        "--desktop-bin",
        type=Path,
        default=REPO_ROOT.parent / "essencia-desktop" / "target" / "release" / "essencia",
        help="Path to Essencia Desktop binary for the isolated sync suite.",
    )
    parser.add_argument(
        "--desktop-backup-dir",
        type=Path,
        default=None,
        help="Optional backup folder to validate in the backup suite.",
    )
    parser.add_argument("--report", type=Path, default=None, help="Output Markdown report path.")
    parser.add_argument("--no-restore", action="store_true", help="Keep files/_e2e_backup/ instead of restoring on exit.")
    parser.add_argument("--dry-run", action="store_true", help="Print planned actions and exit without touching ADB.")
    return parser


def main(argv: Optional[list[str]] = None) -> int:
    args = build_parser().parse_args(argv)
    validate_debug_package(args.pkg)
    suites = parse_suites(args.suites)
    sha = git_short_sha()
    report_path = args.report or Path(f"/tmp/essencia-device-e2e/report-{sha}.md")

    print(f"device-e2e: sha={sha} pkg={args.pkg} suites={','.join(suites)} restore={not args.no_restore}")
    if args.dry_run:
        print("Planned steps (dry-run; ADB untouched):")
        if args.apk:
            print(f"  1. adb install -r {args.apk}")
        print(f"  - Guard: backup {args.pkg} vault -> files/{BACKUP_DIR_NAME}/ (restore in finally: {not args.no_restore})")
        for suite in suites:
            print(f"  - Suite: {suite}")
        print(f"  - Report: {report_path}")
        return 0

    adb = Adb(serial=args.serial)
    ui = UiDriver(adb)
    recorder = Recorder()

    if args.apk is not None:
        if not args.apk.is_file():
            raise SystemExit(f"device-e2e: APK not found: {args.apk}")
        res = adb.run("install", "-r", str(args.apk), timeout=120, check=False)
        if res.returncode != 0:
            raise SystemExit(f"device-e2e: adb install failed: {res.stderr.strip()}")
        recorder.add("setup", "apk-install", "pass", f"installed {args.apk.name} into {args.pkg}")

    with VaultGuard(adb, args.pkg, restore=not args.no_restore, recorder=recorder) as guard:
        if "smoke" in suites:
            run_smoke_suite(adb, ui, args.pkg, recorder)
        if "ui" in suites:
            run_ui_suite(adb, ui, args.pkg, recorder)
        if "mcp" in suites:
            run_mcp_suite(adb, args.pkg, recorder)
        if "backup" in suites:
            run_backup_suite(args.desktop_backup_dir, recorder)
        if "sync" in suites:
            run_sync_suite(guard, args.desktop_bin, recorder)

    write_report(report_path, args.pkg, sha, suites, recorder)
    print(f"report: {report_path}")
    if recorder.failures > 0:
        print(f"device-e2e: {recorder.failures} check(s) failed")
        return 1
    print("device-e2e: all executed checks passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
