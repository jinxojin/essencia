#!/usr/bin/env python3
"""THIRD_PARTY_NOTICES.md coherence check.

Stdlib only. The notices file ships in every release, but nothing
kept its versions in step with the resolved dependency graph:
Dependabot bumps Cargo.lock / build.gradle.kts weekly and the table
silently went stale (base64, rusqlite, iroh, JNA, ZXing, ...).

Checks, for every table row in THIRD_PARTY_NOTICES.md whose version
cell is a plain version (or a `a / b` pair):

  * Rust rows (first cell is a bare crate name, or `a / b` crate
    names): each stated version must be present for that crate in
    Cargo.lock. A crate may legitimately appear twice in the lock
    (two semver lines); the stated version must be one of them.
  * Android rows (first cell in GRADLE_ROWS below): each stated
    version must match the pin in android/app/build.gradle.kts for
    the mapped coordinate.

Rows with prose version cells (`(Cargo.lock)`, ranges, family
listings) are skipped by design; the uniffi family row is checked
through its first named crate.

Modes:
  (default)     check the repo files, exit 1 on any drift
  --self-test   exercise the parsers offline, no repo files read
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
NOTICES = ROOT / "THIRD_PARTY_NOTICES.md"
CARGO_LOCK = ROOT / "Cargo.lock"
GRADLE = ROOT / "android" / "app" / "build.gradle.kts"

VERSION_RE = re.compile(r"^\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?$")
CRATE_RE = re.compile(r"^[a-z][a-z0-9_-]*$")

# Notices first-cell label -> Gradle coordinate whose pin must match.
GRADLE_ROWS = {
    "JNA (`net.java.dev.jna:jna` @aar)": "net.java.dev.jna:jna",
    "ZXing core (`com.google.zxing:core`)": "com.google.zxing:core",
    "zxing-android-embedded (`com.journeyapps`)": "com.journeyapps:zxing-android-embedded",
    "AndroidX core-ktx / activity-compose": None,  # pair, handled below
    "Jetpack Compose BOM (ui, ui-graphics, material3, ui-tooling-preview)": "androidx.compose:compose-bom",
    "kotlinx-coroutines-android": "org.jetbrains.kotlinx:kotlinx-coroutines-android",
    "LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android`)": "com.google.ai.edge.litertlm:litertlm-android",
}
GRADLE_PAIR_ROWS = {
    "AndroidX core-ktx / activity-compose": (
        "androidx.core:core-ktx",
        "androidx.activity:activity-compose",
    ),
}
# Rows whose version is verified by other means (build-time AAR
# download with SHA-256 pin, not a Gradle coordinate).
SKIP_ROWS = {
    "sherpa-onnx (`sherpa-onnx-2.0.4.aar`, SHA-256 verified at build time)",
    "libc",
}


def parse_lock(text: str) -> dict[str, set[str]]:
    """crate name -> set of locked versions."""
    locked: dict[str, set[str]] = {}
    for name, version in re.findall(
        r'\[\[package\]\]\nname = "([^"]+)"\nversion = "([^"]+)"', text
    ):
        locked.setdefault(name, set()).add(version)
    return locked


def parse_gradle_pins(text: str) -> dict[str, str]:
    """`group:artifact` -> pinned version from coordinate strings."""
    pins: dict[str, str] = {}
    for group, artifact, version in re.findall(
        r'"([\w.-]+):([\w.-]+):([\d][\w.-]*?)(?:@aar)?"', text
    ):
        pins.setdefault(f"{group}:{artifact}", version)
    return pins


def parse_notice_rows(text: str) -> list[tuple[str, str]]:
    """(first cell, version cell) for Markdown table rows."""
    rows = []
    for line in text.splitlines():
        line = line.strip()
        if not line.startswith("|") or "---" in line:
            continue
        cells = [cell.strip() for cell in line.strip("|").split("|")]
        if len(cells) >= 2 and cells[0] not in ("Crate", "Dependency"):
            rows.append((cells[0], cells[1]))
    return rows


def check(notices: str, lock: str, gradle: str) -> list[str]:
    locked = parse_lock(lock)
    pins = parse_gradle_pins(gradle)
    findings: list[str] = []
    for label, version_cell in parse_notice_rows(notices):
        if label in SKIP_ROWS:
            continue
        versions = [v.strip() for v in version_cell.split("/")]
        if not all(VERSION_RE.match(v) or re.match(r"^\d{4}\.\d{2}\.\d{2}$", v) for v in versions):
            continue  # prose version cell: out of scope by design
        if label in GRADLE_PAIR_ROWS:
            for coordinate, stated in zip(GRADLE_PAIR_ROWS[label], versions):
                actual = pins.get(coordinate)
                if actual != stated:
                    findings.append(
                        f"{label}: notices {stated} != gradle {coordinate} {actual}"
                    )
            continue
        if label in GRADLE_ROWS:
            coordinate = GRADLE_ROWS[label]
            actual = pins.get(coordinate) if coordinate else None
            if actual != versions[0]:
                findings.append(
                    f"{label}: notices {versions[0]} != gradle {coordinate} {actual}"
                )
            continue
        # Rust row: bare crate name, `a / b` names, or the uniffi
        # family listing (first named crate carries the version).
        names = [n.strip() for n in label.split("/")]
        if label.startswith("uniffi + family"):
            names = ["uniffi"]
        if not all(CRATE_RE.match(n) for n in names):
            continue
        if len(names) != len(versions):
            findings.append(f"{label}: {len(names)} names vs {len(versions)} versions")
            continue
        for name, stated in zip(names, versions):
            actual = locked.get(name, set())
            if stated not in actual:
                findings.append(
                    f"{name}: notices {stated} not in Cargo.lock {sorted(actual)}"
                )
    return findings


def self_test() -> int:
    lock = (
        '[[package]]\nname = "base64"\nversion = "0.22.1"\n\n'
        '[[package]]\nname = "base64"\nversion = "0.23.1"\n\n'
        '[[package]]\nname = "serde"\nversion = "1.0.230"\n\n'
        '[[package]]\nname = "serde_json"\nversion = "1.0.157"\n'
    )
    gradle = 'implementation("net.java.dev.jna:jna:5.19.1@aar")'
    good = (
        "| base64 | 0.23.1 | MIT | |\n"
        "| serde / serde_json | 1.0.230 / 1.0.157 | MIT | |\n"
        "| JNA (`net.java.dev.jna:jna` @aar) | 5.19.1 | Apache-2.0 | |\n"
        "| libc | (Cargo.lock) | MIT | |\n"
    )
    bad = good.replace("0.23.1", "0.22.0").replace("5.19.1", "5.14.0")
    assert check(good, lock, gradle) == [], check(good, lock, gradle)
    findings = check(bad, lock, gradle)
    assert len(findings) == 2, findings
    print("check-notices self-test: ok")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    findings = check(
        NOTICES.read_text(encoding="utf-8"),
        CARGO_LOCK.read_text(encoding="utf-8"),
        GRADLE.read_text(encoding="utf-8"),
    )
    for finding in findings:
        print(f"notices drift: {finding}")
    if findings:
        print(f"check-notices: {len(findings)} drifted row(s) in THIRD_PARTY_NOTICES.md")
        return 1
    print("check-notices: THIRD_PARTY_NOTICES.md matches Cargo.lock + gradle pins")
    return 0


if __name__ == "__main__":
    sys.exit(main())
