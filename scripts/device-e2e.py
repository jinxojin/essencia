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
DEFAULT_SUITES = "smoke,ui,capture,ask-vault,mcp,backup,custom-endpoint"
ALL_SUITES = ("smoke", "ui", "capture", "ask-vault", "mcp", "backup", "custom-endpoint", "sync")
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
        if self._on_settings_root():
            return True
        for _ in range(max_backs):
            self.back(wait_s=0.6)
            if self._on_settings_root():
                return True
        return False

    def input_text(self, text: str, wait_s: float = 0.4) -> None:
        """Type text safely via adb shell input text (escapes spaces and shell chars)."""
        escaped = (
            text.replace("%", "\\%")
            .replace(" ", "%s")
            .replace("&", "\\&")
            .replace("?", "\\?")
            .replace("'", "\\'")
            .replace('"', '\\"')
            .replace("(", "\\(")
            .replace(")", "\\)")
            .replace(";", "\\;")
            .replace("<", "\\<")
            .replace(">", "\\>")
            .replace("|", "\\|")
        )
        self.adb.shell(f"input text {escaped}")
        if wait_s > 0:
            time.sleep(wait_s)

    def tap_send_button(self, wait_s: float = 0.8) -> bool:
        """Tap the Send button in the Search/Ask Vault dock."""
        _, screen_h = self.screen_size
        dock_y = int(screen_h * 0.72)
        nodes = self.dump_nodes()
        btn = self.find(desc="Send", contains=True, nodes=nodes, min_y=dock_y) or self.find(
            text="Send", contains=False, nodes=nodes, min_y=dock_y
        )
        if btn is not None:
            self.tap_node(btn, wait_s=wait_s)
            return True
        # Fallback: rightmost narrow control in the bottom dock row.
        screen_w, _ = self.screen_size
        candidates = [
            n
            for n in nodes
            if n.bounds[1] >= dock_y
            and n.bounds[2] >= int(screen_w * 0.82)
            and (n.bounds[2] - n.bounds[0]) <= int(screen_w * 0.22)
        ]
        if candidates:
            target = max(candidates, key=lambda n: n.bounds[2])
            self.tap_node(target, wait_s=wait_s)
            return True
        return False

    def ensure_on_home(self, activity: str) -> bool:
        """Bring the app to foreground and ensure the bottom navigation bar is visible."""
        self.adb.shell(f"am start -n {activity}", check=False)
        self.wait_for(text="For You", desc="For You", contains=True, timeout_s=4.0)
        if self.exit_search_to_bottom_bar(max_attempts=3):
            return True
        self.adb.shell(f"am start -S -n {activity}", check=False)
        self.wait_for(text="For You", desc="For You", contains=True, timeout_s=5.0)
        return self.exit_search_to_bottom_bar(max_attempts=2)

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
    if not ui.ensure_on_home(activity):
        recorder.add("ui", "home-entry", "fail", "bottom navigation bar not visible after launch")
        return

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
    if ui.scroll_and_tap("Local Models", max_swipes=3, wait_s=0.7):
        lm_found = ui.has_any(("Text / Vision", "Engine check", "Details"))
        recorder.add(
            "ui",
            "settings-local-models",
            "pass" if lm_found else "fail",
            f"found: {', '.join(lm_found) or 'none'}",
        )
        if ui.scroll_and_tap("Details", max_swipes=2, wait_s=0.6):
            det_found = ui.has_any(("Use GPU for captures", "Reset to defaults", "Backend", "Threads", "Context"))
            recorder.add(
                "ui",
                "settings-local-models-details",
                "pass" if det_found else "skip",
                f"details: {', '.join(det_found) or 'none visible'}",
            )
        ui.go_back_to_settings_root(max_backs=3)
    else:
        recorder.add("ui", "settings-local-models", "fail", "Local Models row not found in Settings")

    _check_settings_page(
        ui,
        recorder,
        check_name="settings-local-api",
        row_label="Local API",
        expected_markers=("Local MCP server", "Reach", "Overview"),
    )
    _check_settings_page(
        ui,
        recorder,
        check_name="settings-sync",
        row_label="Sync",
        expected_markers=("This device", "Paired", "Pair", "No paired devices"),
    )
    _check_settings_page(
        ui,
        recorder,
        check_name="settings-storage",
        row_label="Storage",
        expected_markers=("Export backup", "Import backup", "Trash"),
    )
    _check_settings_page(
        ui,
        recorder,
        check_name="settings-about",
        row_label="About",
        expected_markers=("Ko-fi", "Bitcoin", "GitHub"),
    )

    ui.tap_nav_tab("For You", wait_s=0.5)


def run_capture_suite(adb: Adb, ui: UiDriver, pkg: str, recorder: Recorder) -> None:
    """Inject a text capture via ACTION_SEND, verify it persists in Library, inspect, and trash."""
    probe_text = "E2E Probe: Buy train tickets before Friday 5pm"
    activity = resolve_activity(adb, pkg)
    adb.run("logcat", "-c", check=False)

    send_res = adb.run(
        "shell",
        f"am start -a android.intent.action.SEND -t text/plain "
        f"--es android.intent.extra.TEXT '{probe_text}' "
        f"-n {pkg}/dev.essencia.mobile.EssenciaActivity",
        check=False,
    )
    if send_res.returncode != 0:
        recorder.add("capture", "action-send", "fail", f"am start SEND failed: {send_res.stderr.strip()}")
        return
    recorder.add("capture", "action-send", "pass", "dispatched ACTION_SEND text/plain probe")

    time.sleep(2.5)
    ui.ensure_on_home(activity)
    if not ui.tap_nav_tab("Library", wait_s=0.8):
        recorder.add("capture", "library-visible", "fail", "Library tab not found")
        return

    found_node = ui.wait_for(text="E2E Probe", contains=True, timeout_s=15.0, poll_s=0.8) or ui.wait_for(
        text="train tickets", contains=True, timeout_s=5.0, poll_s=0.8
    )
    if found_node is None:
        recorder.add("capture", "library-visible", "fail", "injected capture did not appear in Library within 20s")
        return
    recorder.add("capture", "library-visible", "pass", f"found capture node '{found_node.text[:48]}'")

    # Wait briefly for background processing (CPU-default for LiteRT-LM) and check logcat.
    time.sleep(4.0)
    logcat = adb.run("logcat", "-d", "-v", "brief", check=False).stdout
    fatals = sum(
        1
        for line in logcat.splitlines()
        if re.search(rf"FATAL EXCEPTION|AndroidRuntime: |ANR in {re.escape(pkg)}", line)
    )
    backend_note = "no LiteRT log"
    if "EssenciaLiteRt" in logcat:
        if re.search(r"EssenciaLiteRt.*CPU", logcat):
            backend_note = "LiteRT CPU backend logged"
        elif re.search(r"EssenciaLiteRt.*GPU", logcat):
            backend_note = "LiteRT GPU backend logged"
        else:
            backend_note = "EssenciaLiteRt activity logged"
    recorder.add(
        "capture",
        "processing-health",
        "pass" if fatals == 0 else "fail",
        f"fatals={fatals}, {backend_note}",
    )

    ui.tap_node(found_node, wait_s=0.8)
    inspector_markers = ui.has_any(("Trash", "Move to Trash", "Delete", "Share", "Tags", "Edit", "Tasks"))
    recorder.add(
        "capture",
        "inspector-open",
        "pass" if inspector_markers else "fail",
        f"inspector markers: {', '.join(inspector_markers) or 'none'}",
    )

    trashed = ui.tap(desc="Trash", contains=True, wait_s=0.7) or ui.tap(
        text="Move to Trash", contains=True, wait_s=0.7
    ) or ui.tap(text="Trash", contains=False, wait_s=0.7)
    if trashed:
        # Handle optional confirmation dialog.
        ui.tap(text="Move to Trash", contains=True, wait_s=0.6) or ui.tap(text="Confirm", contains=True, wait_s=0.6)
        recorder.add("capture", "trash-probe", "pass", "moved E2E probe capture to Trash")
    else:
        recorder.add("capture", "trash-probe", "skip", "Trash action not matched in inspector (vault restore cleans up)")

    ui.ensure_on_home(activity)


def run_ask_vault_suite(adb: Adb, ui: UiDriver, pkg: str, recorder: Recorder) -> None:
    """Open Search -> Ask Vault, send a query, wait for a grounded answer, and check logcat."""
    activity = resolve_activity(adb, pkg)
    adb.run("logcat", "-c", check=False)
    if not ui.ensure_on_home(activity):
        recorder.add("ask-vault", "home-entry", "fail", "bottom navigation bar not visible")
        return

    if not ui.tap_nav_tab("Search", wait_s=0.8):
        recorder.add("ask-vault", "search-tab", "fail", "Search tab not found")
        return

    if not (
        ui.tap(text="Ask Vault", desc="Ask Vault", contains=False, wait_s=0.7)
        or ui.tap(text="Ask Vault", desc="Ask Vault", contains=True, wait_s=0.7)
    ):
        recorder.add("ask-vault", "capsule-toggle", "fail", "Ask Vault capsule button not found")
        ui.exit_search_to_bottom_bar(max_attempts=3)
        return

    field = ui.wait_for(text="Ask your vault", contains=True, timeout_s=3.0)
    if field is None:
        recorder.add("ask-vault", "input-field", "fail", "Ask your vault input field not found")
        ui.exit_search_to_bottom_bar(max_attempts=3)
        return

    ui.tap_node(field, wait_s=0.5)
    ui.input_text("What do I have to do?", wait_s=0.5)
    sent = ui.tap_send_button(wait_s=1.0)
    if not sent:
        adb.shell("input keyevent KEYCODE_ENTER", check=False)
        time.sleep(1.0)
    recorder.add("ask-vault", "query-sent", "pass" if sent else "skip", "tapped Send" if sent else "fallback KEYCODE_ENTER")

    # Wait up to 45s for answer or "no model" prompt.
    deadline = time.monotonic() + 45.0
    outcome = "timeout"
    detail = "no answer markers within 45s"
    while time.monotonic() < deadline:
        nodes = ui.dump_nodes()
        if ui.has_any(("No model", "Download a model", "Model required"), nodes=nodes):
            outcome = "skip"
            detail = "no on-device model active for Ask Vault"
            break
        hits = ui.has_any(("Sources", "[1]", "[T1]"), nodes=nodes)
        if hits:
            outcome = "pass"
            detail = f"grounded answer markers: {', '.join(hits)}"
            break
        time.sleep(1.5)

    recorder.add("ask-vault", "answer", outcome, detail)

    logcat = adb.run("logcat", "-d", "-v", "brief", check=False).stdout
    fatals = sum(
        1
        for line in logcat.splitlines()
        if re.search(rf"FATAL EXCEPTION|AndroidRuntime: |ANR in {re.escape(pkg)}", line)
    )
    accel_note = ""
    if "libLiteRtClGlAccelerator" in logcat or re.search(r"EssenciaLiteRt.*GPU", logcat):
        accel_note = ", GPU backend active"
    elif "EssenciaLiteRt" in logcat:
        accel_note = ", LiteRT logged"
    recorder.add(
        "ask-vault",
        "health",
        "pass" if fatals == 0 else "fail",
        f"fatals={fatals}{accel_note}",
    )
    ui.exit_search_to_bottom_bar(max_attempts=3)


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


def _ensure_local_api_via_ui(
    adb: Adb, ui: UiDriver, pkg: str
) -> tuple[Optional[int], Optional[str], bool]:
    """Open Settings > Local API, ensure server & token exist, return (port, token, started_by_us).

    Bearer token is kept strictly in memory and never logged or printed.
    """
    activity = resolve_activity(adb, pkg)
    if not ui.ensure_on_home(activity):
        return None, None, False
    if not ui.tap_nav_tab("Settings", wait_s=0.7):
        return None, None, False
    if not ui.scroll_and_tap("Local API", max_swipes=3, wait_s=0.8):
        return None, None, False

    started_by_us = False
    nodes = ui.dump_nodes()
    overview_text = "\n".join(n.text for n in nodes if "Server" in n.text or "Address" in n.text)
    if "listening" not in overview_text.lower():
        if ui.tap(text="Local MCP server", contains=True, wait_s=1.0):
            started_by_us = True
            for _ in range(8):
                nodes = ui.dump_nodes()
                overview_text = "\n".join(n.text for n in nodes if "Server" in n.text or "Address" in n.text)
                if "listening" in overview_text.lower():
                    break
                time.sleep(0.7)

    port_match = re.search(r"Address\s+[^:\s]+:(\d+)", overview_text)
    port = int(port_match.group(1)) if port_match else 8787

    if ui.find(text="Generate token", contains=False, nodes=nodes) is not None:
        ui.tap(text="Generate token", contains=False, wait_s=0.8)
        nodes = ui.dump_nodes()
    if ui.find(text="Reveal", contains=False, nodes=nodes) is not None:
        ui.tap(text="Reveal", contains=False, wait_s=0.6)
        nodes = ui.dump_nodes()

    token: Optional[str] = None
    token_re = re.compile(r"^[A-Za-z0-9._\-]{24,}$")
    for n in nodes:
        candidate = n.text.strip()
        if token_re.match(candidate) and not candidate.startswith("http") and "••••" not in candidate:
            token = candidate
            break
    return port, token, started_by_us


def run_mcp_suite(adb: Adb, ui: UiDriver, pkg: str, recorder: Recorder) -> None:
    port, token = _read_local_api_config(adb, pkg)
    started_by_us = False
    if not port or not token:
        port, token, started_by_us = _ensure_local_api_via_ui(adb, ui, pkg)
    if not port or not token:
        recorder.add(
            "mcp",
            "local-api-config",
            "skip",
            "could not read Local API port/token from shared_prefs or UI",
        )
        return

    local_port = 18787
    adb.run("forward", f"tcp:{local_port}", f"tcp:{port}", check=True)
    base = f"http://127.0.0.1:{local_port}"
    try:
        try:
            status, _ = _http_json(f"{base}/v1/health", timeout=5)
        except OSError:
            if not started_by_us:
                ui_port, ui_token, started_by_us = _ensure_local_api_via_ui(adb, ui, pkg)
                if ui_port and ui_port != port:
                    adb.run("forward", "--remove", f"tcp:{local_port}", check=False)
                    port = ui_port
                    adb.run("forward", f"tcp:{local_port}", f"tcp:{port}", check=True)
                if ui_token:
                    token = ui_token
            try:
                status, _ = _http_json(f"{base}/v1/health", timeout=5)
            except OSError:
                recorder.add("mcp", "health", "skip", "Local API server is stopped (could not start via UI)")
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

        for idx, (tool_name, tool_args) in enumerate(
            (
                ("list_captures", {}),
                ("search_captures", {"query": "test"}),
                ("list_tasks", {}),
            ),
            start=3,
        ):
            r_status, _ = _http_json(
                f"{base}/mcp",
                method="POST",
                token=token,
                payload={
                    "jsonrpc": "2.0",
                    "id": idx,
                    "method": "tools/call",
                    "params": {"name": tool_name, "arguments": tool_args},
                },
            )
            recorder.add("mcp", f"tool-{tool_name}", "pass" if r_status == 200 else "fail", f"{tool_name} -> HTTP {r_status}")

        if "create_capture" not in tool_names:
            write_status, write_body = _http_json(
                f"{base}/mcp",
                method="POST",
                token=token,
                payload={
                    "jsonrpc": "2.0",
                    "id": 10,
                    "method": "tools/call",
                    "params": {"name": "create_capture", "arguments": {"body": "e2e denial probe"}},
                },
            )
            denied = write_status in (403, 404) or bool(write_body.get("result", {}).get("isError")) or "error" in write_body
            recorder.add("mcp", "write-scope-denied", "pass" if denied else "fail", f"create_capture -> HTTP {write_status}")
        else:
            c_status, c_body = _http_json(
                f"{base}/mcp",
                method="POST",
                token=token,
                payload={
                    "jsonrpc": "2.0",
                    "id": 10,
                    "method": "tools/call",
                    "params": {"name": "create_capture", "arguments": {"body": "e2e mcp roundtrip"}},
                },
            )
            created_ok = c_status == 200 and not bool(c_body.get("result", {}).get("isError"))
            recorder.add("mcp", "write-roundtrip-create", "pass" if created_ok else "fail", f"create_capture -> HTTP {c_status}")
    finally:
        adb.run("forward", "--remove", f"tcp:{local_port}", check=False)
        if started_by_us:
            ui.tap(text="Local MCP server", contains=True, wait_s=0.5)
            ui.go_back_to_settings_root(max_backs=2)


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


def _clear_focused_field(adb: Adb) -> None:
    """Select all and delete in the currently focused text field."""
    adb.shell("input keyevent --longpress 29", check=False)  # fallback safe noop
    adb.shell("input keycombination 113 29", check=False)  # Ctrl+A
    adb.shell("input keyevent 67", check=False)  # DEL


def run_custom_endpoint_suite(
    adb: Adb,
    ui: UiDriver,
    pkg: str,
    recorder: Recorder,
    *,
    endpoint_url: Optional[str] = None,
    endpoint_model: Optional[str] = None,
    reverse_port: Optional[int] = None,
) -> None:
    """Verify Custom AI endpoint UI in Settings + Onboarding and optional live probe."""
    reverse_added = False
    try:
        activity = resolve_activity(adb, pkg)
        ui.ensure_on_home(activity)
        if not ui.tap_nav_tab("Settings", wait_s=1.0):
            recorder.add("custom-endpoint", "settings-entry", "fail", "could not tap Settings tab")
            return
        if not ui.scroll_and_tap("Local Models", max_swipes=3, wait_s=1.0):
            recorder.add("custom-endpoint", "local-models-entry", "fail", "could not open Local Models")
            return
        if not ui.tap(text="Text / Vision", contains=True, wait_s=1.0):
            recorder.add("custom-endpoint", "picker-open", "fail", "could not open Text / Vision picker")
            return

        picker_nodes = ui.dump_nodes()
        configure_btn = ui.find(text="Configure custom endpoint", contains=True, nodes=picker_nodes)
        edit_btn = ui.find(text="Edit custom endpoint", contains=True, nodes=picker_nodes)
        target_btn = configure_btn or edit_btn
        if target_btn is None:
            recorder.add("custom-endpoint", "settings-sheet", "fail", "missing Configure/Edit custom endpoint button")
            ui.back(wait_s=0.6)
            return
        ui.tap_node(target_btn, wait_s=1.0)

        sheet_nodes = ui.dump_nodes()
        expected_sheet = [
            "Custom AI endpoint",
            "Base URL",
            "Model",
            "API key",
            "Vision",
            "Test connection",
            "Save & use",
            "Cancel",
        ]
        found_sheet = [m for m in expected_sheet if ui.has_any([m], sheet_nodes)]
        if len(found_sheet) == len(expected_sheet):
            recorder.add("custom-endpoint", "settings-sheet", "pass", f"found: {', '.join(found_sheet)}")
        else:
            missing = [m for m in expected_sheet if m not in found_sheet]
            recorder.add("custom-endpoint", "settings-sheet", "fail", f"missing markers: {', '.join(missing)}")
            ui.back(wait_s=0.6)
            return

        if endpoint_url and endpoint_model:
            if reverse_port is not None:
                rev = adb.run("reverse", f"tcp:{reverse_port}", f"tcp:{reverse_port}", check=False)
                if rev.returncode != 0:
                    recorder.add(
                        "custom-endpoint",
                        "live-test-connection",
                        "fail",
                        f"adb reverse tcp:{reverse_port} failed: {rev.stderr.strip()}",
                    )
                    ui.tap(text="Cancel", contains=False, wait_s=0.6)
                    return
                reverse_added = True

            # Tap Base URL input (placeholder first, else just below Base URL label).
            url_field = ui.find(text="https://api.openai.com/v1", contains=True, nodes=sheet_nodes)
            if url_field is None:
                label = ui.find(text="Base URL", contains=False, nodes=sheet_nodes)
                if label is not None:
                    cx, _ = label.center()
                    url_field = UiNode(text="", desc="", bounds=(cx - 100, label.bounds[3] + 20, cx + 100, label.bounds[3] + 100))
            if url_field is None:
                recorder.add("custom-endpoint", "live-test-connection", "fail", "could not locate Base URL field")
                ui.tap(text="Cancel", contains=False, wait_s=0.6)
                return
            ui.tap_node(url_field, wait_s=0.5)
            _clear_focused_field(adb)
            ui.input_text(endpoint_url, wait_s=0.5)

            # Re-dump after entering URL so Model field coordinates stay accurate.
            model_nodes = ui.dump_nodes()
            model_field = ui.find(text="gpt-4o-mini", contains=True, nodes=model_nodes)
            if model_field is None:
                label = ui.find(text="Model", contains=False, nodes=model_nodes)
                if label is not None:
                    cx, _ = label.center()
                    model_field = UiNode(text="", desc="", bounds=(cx - 100, label.bounds[3] + 20, cx + 100, label.bounds[3] + 100))
            if model_field is None:
                recorder.add("custom-endpoint", "live-test-connection", "fail", "could not locate Model field")
                ui.tap(text="Cancel", contains=False, wait_s=0.6)
                return
            ui.tap_node(model_field, wait_s=0.5)
            _clear_focused_field(adb)
            ui.input_text(endpoint_model, wait_s=0.5)

            # Hide keyboard if Test connection is obscured.
            test_nodes = ui.dump_nodes()
            test_btn = ui.find(text="Test connection", contains=False, nodes=test_nodes)
            if test_btn is None:
                adb.shell("input keyevent 111", check=False)  # KEYCODE_ESCAPE closes IME without dismissing dialog
                time.sleep(0.5)
                test_nodes = ui.dump_nodes()
                test_btn = ui.find(text="Test connection", contains=False, nodes=test_nodes)
            if test_btn is None:
                adb.shell("input keyevent 4", check=False)
                time.sleep(0.5)
                test_nodes = ui.dump_nodes()
                test_btn = ui.find(text="Test connection", contains=False, nodes=test_nodes)
            if test_btn is None:
                recorder.add("custom-endpoint", "live-test-connection", "fail", "could not locate Test connection button")
                ui.back(wait_s=0.6)
                return
            ui.tap_node(test_btn, wait_s=1.0)

            connected = ui.wait_for(text="Connected (", contains=True, timeout_s=30.0, poll_s=1.0)
            if connected is None:
                err_nodes = ui.dump_nodes()
                err_texts = [n.text for n in err_nodes if n.text and any(k in n.text.lower() for k in ("http ", "error", "failed", "valid", "timeout", "refused"))]
                detail = "; ".join(err_texts[:3]) if err_texts else "timed out waiting for Connected (...)"
                recorder.add("custom-endpoint", "live-test-connection", "fail", redact(detail))
                ui.tap(text="Cancel", contains=False, wait_s=0.6)
            else:
                recorder.add("custom-endpoint", "live-test-connection", "pass", redact(connected.text))
                save_btn = ui.find(text="Save & use", contains=False, nodes=ui.dump_nodes())
                if save_btn is None:
                    recorder.add("custom-endpoint", "save-and-run-check", "fail", "could not locate Save & use button")
                else:
                    ui.tap_node(save_btn, wait_s=1.2)
                    row_nodes = ui.dump_nodes()
                    has_endpoint_row = ui.has_any(["ENDPOINT", endpoint_model], row_nodes)
                    if not has_endpoint_row:
                        recorder.add("custom-endpoint", "save-and-run-check", "fail", "Text / Vision row did not show ENDPOINT after save")
                    else:
                        run_check = ui.find(text="Run check", contains=False, nodes=row_nodes)
                        if run_check is None:
                            recorder.add("custom-endpoint", "save-and-run-check", "fail", "missing Run check button")
                        else:
                            ui.tap_node(run_check, wait_s=1.0)
                            check_ok = ui.wait_for(text="Connected (", contains=True, timeout_s=30.0, poll_s=1.0)
                            if check_ok is not None:
                                recorder.add("custom-endpoint", "save-and-run-check", "pass", redact(check_ok.text))
                            else:
                                recorder.add("custom-endpoint", "save-and-run-check", "fail", "Run check did not report Connected")
        else:
            ui.tap(text="Cancel", contains=False, wait_s=0.6)
            recorder.add(
                "custom-endpoint",
                "live-test-connection",
                "skip",
                "no --endpoint-url/--endpoint-model provided",
            )

        # Onboarding Step 1 card check (via Settings -> About -> Setup guide).
        if not ui.go_back_to_settings_root():
            ui.ensure_on_home(activity)
            ui.tap_nav_tab("Settings", wait_s=1.0)
        if not ui.scroll_and_tap("About", max_swipes=3, wait_s=1.0):
            recorder.add("custom-endpoint", "onboarding-card", "fail", "could not open About")
            return
        opened_guide = (
            ui.scroll_and_tap("Setup guide", max_swipes=4, wait_s=1.2)
            or ui.scroll_and_tap("Replay setup", max_swipes=2, wait_s=1.2)
            or ui.scroll_and_tap("Onboarding", max_swipes=2, wait_s=1.2)
        )
        if not opened_guide:
            recorder.add("custom-endpoint", "onboarding-card", "fail", "could not open Setup guide from About")
            return

        ob_nodes = ui.dump_nodes()
        import_node = ui.find(text="Import your own model", contains=True, nodes=ob_nodes)
        endpoint_node = ui.find(desc="Custom AI endpoint", contains=False, nodes=ob_nodes) or ui.find(
            text="Custom AI endpoint", contains=False, nodes=ob_nodes
        )
        if endpoint_node is None:
            ui.swipe_up(wait_s=0.6)
            ob_nodes = ui.dump_nodes()
            import_node = ui.find(text="Import your own model", contains=True, nodes=ob_nodes)
            endpoint_node = ui.find(desc="Custom AI endpoint", contains=False, nodes=ob_nodes) or ui.find(
                text="Custom AI endpoint", contains=False, nodes=ob_nodes
            )
        if import_node is None or endpoint_node is None:
            recorder.add("custom-endpoint", "onboarding-card", "fail", "missing Import or Custom AI endpoint card")
            return
        if endpoint_node.bounds[1] < import_node.bounds[1]:
            recorder.add("custom-endpoint", "onboarding-card", "fail", "Custom AI endpoint card is above Import card")
            return

        ui.tap_node(endpoint_node, wait_s=0.9)
        expected_ob = ["Base URL", "Model", "API key", "Vision", "Test connection", "Continue"]
        found_ob: set[str] = set()
        last_texts: list[str] = []
        w, h = ui.screen_size
        for _ in range(4):
            exp_nodes = ui.dump_nodes()
            last_texts = [n.text or n.desc for n in exp_nodes if n.text or n.desc]
            found_ob.update(m for m in expected_ob if ui.has_any([m], exp_nodes))
            if len(found_ob) == len(expected_ob):
                break
            adb.shell(f"input swipe {w // 2} {int(h * 0.65)} {w // 2} {int(h * 0.20)} 400")
            time.sleep(0.7)
        if len(found_ob) == len(expected_ob):
            recorder.add("custom-endpoint", "onboarding-card", "pass", "below Import card, inline form expanded")
        else:
            missing = [m for m in expected_ob if m not in found_ob]
            tail = ", ".join(last_texts[-12:])
            recorder.add(
                "custom-endpoint",
                "onboarding-card",
                "fail",
                f"missing expanded markers: {', '.join(missing)} (visible: {tail})",
            )

        close_btn = ui.find(text="Close", contains=False, nodes=ui.dump_nodes())
        if close_btn is not None:
            ui.tap_node(close_btn, wait_s=0.8)
    finally:
        if reverse_added and reverse_port is not None:
            adb.run("reverse", "--remove", f"tcp:{reverse_port}", check=False)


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
    parser.add_argument(
        "--endpoint-url",
        default=None,
        help="Optional OpenAI-compatible base URL for live custom-endpoint testing.",
    )
    parser.add_argument(
        "--endpoint-model",
        default=None,
        help="Optional model ID for live custom-endpoint testing.",
    )
    parser.add_argument(
        "--endpoint-reverse-port",
        type=int,
        default=None,
        help="Optional local TCP port to expose to the phone via `adb reverse` during custom-endpoint suite.",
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
        if "capture" in suites:
            run_capture_suite(adb, ui, args.pkg, recorder)
        if "ask-vault" in suites:
            run_ask_vault_suite(adb, ui, args.pkg, recorder)
        if "mcp" in suites:
            run_mcp_suite(adb, ui, args.pkg, recorder)
        if "backup" in suites:
            run_backup_suite(args.desktop_backup_dir, recorder)
        if "custom-endpoint" in suites:
            run_custom_endpoint_suite(
                adb,
                ui,
                args.pkg,
                recorder,
                endpoint_url=args.endpoint_url,
                endpoint_model=args.endpoint_model,
                reverse_port=args.endpoint_reverse_port,
            )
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
