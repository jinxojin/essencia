#!/usr/bin/env python3
"""Generate android theme/GeneratedTokens.kt from desktop design/TOKENS.toml.

Python 3 stdlib only: tomllib on 3.11+, minimal TOML-subset fallback below.
The desktop repo's design/TOKENS.toml is the single source of truth for
every canonical color hex, spacing step, radius, and type size; this script
emits the Kotlin mirror deterministically (fixed key order, uppercase hex,
no timestamps) so `--check` can gate drift.

Usage:
    python3 scripts/gen_tokens.py             # regenerate GeneratedTokens.kt
    python3 scripts/gen_tokens.py --check     # exit 0 iff the file is current
    python3 scripts/gen_tokens.py --input PATH --output PATH

Mobile-only tokens (highlightFill, highlightInk, greyStrong, widgetSurface)
are intentionally NOT generated here — they live in theme/Tokens.kt, which
delegates every canonical value to the generated file.
"""

from __future__ import annotations

import argparse
import difflib
import os
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
DEFAULT_OUTPUT = (
    REPO_ROOT
    / "android/app/src/main/java/dev/essencia/mobile/theme/GeneratedTokens.kt"
)

PALETTES = (("light", "Light"), ("dark", "Dark"), ("extra_dark", "ExtraDark"))

# (toml key, kotlin field) in canonical order — mirrors TokensParityTest and
# docs/DESIGN_SYSTEM.md, and makes output independent of TOML key order.
COLOR_TOKENS = (
    ("background", "background"),
    ("surface", "surface"),
    ("surface_raised", "surfaceRaised"),
    ("text_display", "textDisplay"),
    ("text_primary", "textPrimary"),
    ("text_secondary", "textSecondary"),
    ("text_muted", "textMuted"),
    ("divider_subtle", "dividerSubtle"),
    ("divider_strong", "dividerStrong"),
    ("accent", "accent"),
    ("accent_text", "accentText"),
    ("accent_ink", "accentInk"),
    ("focus_ring", "focusRing"),
    ("success", "success"),
    ("warning", "warning"),
    ("error", "error"),
    ("essential_yellow", "essentialYellow"),
    ("essential_yellow_ink", "essentialYellowInk"),
    ("essential_yellow_text", "essentialYellowText"),
    ("essential_yellow_surface", "essentialYellowSurface"),
)

SPACING_TOKENS = ("xs", "sm", "smd", "md", "mlg", "lg", "xl", "xxl", "xxxl")
RADIUS_TOKENS = ("none", "small", "medium", "pill")
TYPE_TOKENS = ("display", "xl", "lg", "md", "body", "small", "caption")

HEX_RE = re.compile(r"^#[0-9A-Fa-f]{6}$")


def fail(message: str) -> None:
    print(f"gen_tokens: error: {message}", file=sys.stderr)
    raise SystemExit(1)


def strip_comment(line: str) -> str:
    """Cut a `#` comment outside double quotes (hex values contain #)."""
    in_quotes = False
    for index, char in enumerate(line):
        if char == '"':
            in_quotes = not in_quotes
        elif char == "#" and not in_quotes:
            return line[:index]
    return line


def parse_scalar(raw: str):
    if len(raw) >= 2 and raw.startswith('"') and raw.endswith('"'):
        return raw[1:-1]
    if raw == "true":
        return True
    if raw == "false":
        return False
    try:
        return int(raw)
    except ValueError:
        pass
    try:
        return float(raw)
    except ValueError:
        pass
    return raw  # arrays/inline tables — unused by this generator


def parse_toml_fallback(text: str) -> dict:
    """Minimal TOML-subset parser (section headers + scalar key/values) for
    Python < 3.11; only the shapes TOKENS.toml uses are supported."""
    root: dict = {}
    node = root
    for raw_line in text.splitlines():
        line = strip_comment(raw_line).strip()
        if not line:
            continue
        if line.startswith("[") and line.endswith("]"):
            node = root
            for part in [part.strip() for part in line[1:-1].split(".")]:
                node = node.setdefault(part, {})
            continue
        if "=" not in line:
            continue
        key, _, value = line.partition("=")
        node[key.strip()] = parse_scalar(value.strip())
    return root


def load_tokens(path: Path) -> dict:
    try:
        import tomllib
    except ModuleNotFoundError:
        tomllib = None
    if tomllib is not None:
        with path.open("rb") as handle:
            return tomllib.load(handle)
    return parse_toml_fallback(path.read_text(encoding="utf-8"))


def section(node: dict, *keys: str, context: str) -> dict:
    for key in keys:
        if not isinstance(node, dict) or key not in node:
            fail(f"TOKENS.toml missing [{context}.{key}]")
        node = node[key]
    if not isinstance(node, dict):
        fail(f"TOKENS.toml [{context}] is not a table")
    return node


def exact_keys(mapping: dict, expected: list[str], context: str) -> None:
    missing = [key for key in expected if key not in mapping]
    unexpected = [key for key in mapping if key not in expected]
    if missing or unexpected:
        fail(
            f"{context}: expected exactly {expected}; "
            f"missing={missing}, unexpected={unexpected}"
        )


def int_value(mapping: dict, key: str, context: str) -> int:
    value = mapping[key]
    if isinstance(value, bool) or not isinstance(value, int):
        fail(f"{context}/{key}: expected an integer, got {value!r}")
    if value < 0:
        fail(f"{context}/{key}: expected a non-negative integer, got {value}")
    return value


def hex_value(mapping: dict, key: str, context: str) -> str:
    value = mapping[key]
    if not isinstance(value, str) or not HEX_RE.match(value):
        fail(f"{context}/{key}: expected a #RRGGBB hex string, got {value!r}")
    return value[1:].upper()


def collect(tokens: dict) -> dict:
    colors = section(tokens, "colors", context="colors")
    exact_keys(colors, [variant for variant, _ in PALETTES], "[colors]")
    palettes = {}
    for variant, kotlin_name in PALETTES:
        entries = section(colors, variant, context=f"colors.{variant}")
        exact_keys(entries, [key for key, _ in COLOR_TOKENS], f"[colors.{variant}]")
        palettes[kotlin_name] = {
            kotlin_field: hex_value(entries, toml_key, f"colors.{variant}")
            for toml_key, kotlin_field in COLOR_TOKENS
        }
    spacing = section(tokens, "spacing", context="spacing")
    exact_keys(spacing, list(SPACING_TOKENS), "[spacing]")
    radius = section(tokens, "radius", context="radius")
    exact_keys(radius, list(RADIUS_TOKENS), "[radius]")
    types = section(
        section(tokens, "typography", context="typography"),
        "desktop",
        context="typography.desktop",
    )
    exact_keys(types, list(TYPE_TOKENS), "[typography.desktop]")
    return {
        "palettes": palettes,
        "spacing": {key: int_value(spacing, key, "spacing") for key in SPACING_TOKENS},
        "radius": {key: int_value(radius, key, "radius") for key in RADIUS_TOKENS},
        "types": {key: int_value(types, key, "typography.desktop") for key in TYPE_TOKENS},
    }


HEADER_LINES = (
    "// ---------------------------------------------------------------------------",
    "// DO NOT EDIT — generated by scripts/gen_tokens.py.",
    "//",
    "// Canonical design tokens from the desktop repo's design/TOKENS.toml",
    "// (single source of truth). Regenerate after any TOKENS.toml change:",
    "//",
    "//     python3 scripts/gen_tokens.py            # write this file",
    "//     python3 scripts/gen_tokens.py --check    # verify this file is current",
    "//",
    "// Mobile-only tokens (highlightFill, highlightInk, greyStrong,",
    "// widgetSurface) are intentionally not generated here — they live in",
    "// Tokens.kt, which delegates every canonical value to this file.",
    "// ---------------------------------------------------------------------------",
)


def render(data: dict) -> str:
    out = list(HEADER_LINES)
    out.append("")
    out.append("package dev.essencia.mobile.theme")
    out.append("")
    out.append("import androidx.compose.ui.graphics.Color")
    out.append("import androidx.compose.ui.unit.Dp")
    out.append("import androidx.compose.ui.unit.TextUnit")
    out.append("import androidx.compose.ui.unit.dp")
    out.append("import androidx.compose.ui.unit.sp")
    out.append("")
    out.append("/** Canonical palette: the 20 TOKENS.toml [colors.*] tokens, no mobile-only extras. */")
    out.append("internal class GeneratedColorPalette(")
    for index, (_, kotlin_name) in enumerate(COLOR_TOKENS):
        separator = "," if index < len(COLOR_TOKENS) - 1 else ""
        out.append(f"    val {kotlin_name}: Color{separator}")
    out.append(")")
    out.append("")
    out.append("/** TOKENS.toml [colors.light] / [colors.dark] / [colors.extra_dark]. */")
    out.append("internal object GeneratedPalettes {")
    for _, kotlin_name in PALETTES:
        entries = data["palettes"][kotlin_name]
        out.append(f"    val {kotlin_name} = GeneratedColorPalette(")
        for _, kotlin_field in COLOR_TOKENS:
            out.append(f"        {kotlin_field} = Color(0xFF{entries[kotlin_field]}),")
        out.append("    )")
    out.append("}")
    out.append("")
    out.append("/** TOKENS.toml [spacing] — strict 4dp grid. */")
    out.append("internal object GeneratedSpacing {")
    for key in SPACING_TOKENS:
        out.append(f"    val {key}: Dp = {data['spacing'][key]}.dp")
    out.append("}")
    out.append("")
    out.append("/** TOKENS.toml [radius]. */")
    out.append("internal object GeneratedRadius {")
    for key in RADIUS_TOKENS:
        out.append(f"    val {key}: Dp = {data['radius'][key]}.dp")
    out.append("}")
    out.append("")
    out.append("/** TOKENS.toml [typography.desktop] (applied as sp on mobile). */")
    out.append("internal object GeneratedTypeSizes {")
    for key in TYPE_TOKENS:
        out.append(f"    val {key}: TextUnit = {data['types'][key]}.sp")
    out.append("}")
    return "\n".join(out) + "\n"


def default_input() -> Path:
    env = os.environ.get("ESSENCIA_DESKTOP_REPO")
    if env:
        candidate = Path(env) / "design" / "TOKENS.toml"
        if candidate.is_file():
            return candidate
    return REPO_ROOT.parent / "essencia-desktop" / "design" / "TOKENS.toml"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate theme/GeneratedTokens.kt from desktop design/TOKENS.toml."
    )
    parser.add_argument(
        "--input",
        type=Path,
        default=None,
        help="desktop design/TOKENS.toml (default: sibling essencia-desktop checkout)",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=DEFAULT_OUTPUT,
        help="GeneratedTokens.kt path to write (default: android theme dir)",
    )
    parser.add_argument(
        "--check",
        action="store_true",
        help="verify the output file matches the generator; exit 1 on drift",
    )
    args = parser.parse_args(argv)

    input_path = args.input or default_input()
    if not input_path.is_file():
        fail(
            f"TOKENS.toml not found at {input_path} "
            "(pass --input or set ESSENCIA_DESKTOP_REPO)"
        )
    rendered = render(collect(load_tokens(input_path)))

    if args.check:
        if not args.output.is_file():
            print(
                f"gen_tokens: {args.output} is missing — "
                "run without --check to generate it",
                file=sys.stderr,
            )
            return 1
        current = args.output.read_text(encoding="utf-8")
        if current == rendered:
            print(f"gen_tokens: {args.output} is up to date with {input_path}")
            return 0
        diff = difflib.unified_diff(
            current.splitlines(),
            rendered.splitlines(),
            fromfile=str(args.output),
            tofile=f"generated from {input_path}",
            lineterm="",
        )
        print("\n".join(diff))
        print(
            f"gen_tokens: {args.output} is stale vs {input_path} — "
            "run: python3 scripts/gen_tokens.py",
            file=sys.stderr,
        )
        return 1

    args.output.write_text(rendered, encoding="utf-8")
    print(f"gen_tokens: wrote {args.output} from {input_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())