#!/usr/bin/env python3
"""Generate the 34 Dot Matrix (11x11) icon drawables for the app UI.

30 glyphs + 4 inactive dock variants (the active/inactive pairs for
For You, Library, Search, and Settings share one 11x11 footprint).

Every ic_*_dot.xml shares one geometry spec so the pack reads as one
family: 24x24 viewport, live box 2.0..22.0, cell pitch 20/11, dot
radius 0.73 (about 0.40 of the pitch, so neighbors keep a crisp gap).
The 11 core grids (dock + settings) are canonical; the 19 action and
media grids are authored on the same canvas.

Usage:
    python3 scripts/gen_icons.py             # write the 34 drawables
    python3 scripts/gen_icons.py --check     # exit 0 iff files are current
    python3 scripts/gen_icons.py --preview   # print the grids as ASCII
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[1]
DRAWABLE_DIR = REPO_ROOT / "android/app/src/main/res/drawable"

# Dot geometry: live box 2..22, 11 cells, pitch 20/11.
SPAN = 20.0
CELLS = 11
STEP = SPAN / CELLS
RADIUS = 0.73
INSET = 2.0

GRIDS: dict[str, list[str]] = {
    # Dock active (selected) — filled / bold variants.
    "foryou": [
        "...........",
        ".....#.....",
        ".....#.....",
        "....###....",
        "...#####...",
        ".#########.",
        "...#####...",
        "....###....",
        ".....#.....",
        ".....#.....",
        "...........",
    ],
    "library": [
        ".....#.....",
        "...#####...",
        ".#########.",
        "...#####...",
        ".....#.....",
        ".##.....##.",
        "...##.##...",
        ".....#.....",
        ".##.....##.",
        "...##.##...",
        ".....#.....",
    ],
    "search": [
        "...........",
        "..#####....",
        ".#######...",
        ".##...##...",
        ".##...##...",
        ".#######...",
        "..#####....",
        "......##...",
        ".......##..",
        "........##.",
        "...........",
    ],
    "settings": [
        "..###......",
        ".#########.",
        "..###......",
        "...........",
        "......###..",
        ".#########.",
        "......###..",
        "...........",
        "...###.....",
        ".#########.",
        "...###.....",
    ],
    # Dock inactive (unselected) — hollow / lighter variants on the exact
    # same footprint (2026-12-24 dock-pair handout): zero positional jump
    # when the tab selection flips.
    "foryou_outline": [
        "...........",
        ".....#.....",
        ".....#.....",
        "....#.#....",
        "...#...#...",
        ".##.....##.",
        "...#...#...",
        "....#.#....",
        ".....#.....",
        ".....#.....",
        "...........",
    ],
    "library_outline": [
        ".....#.....",
        "...##.##...",
        ".##.....##.",
        "...##.##...",
        ".....#.....",
        ".#.......#.",
        "..##...##..",
        ".....#.....",
        ".#.......#.",
        "..##...##..",
        ".....#.....",
    ],
    "search_outline": [
        "...........",
        "..#####....",
        ".#.....#...",
        ".#.....#...",
        ".#.....#...",
        ".#.....#...",
        "..#####....",
        ".......#...",
        "........#..",
        ".........#.",
        "...........",
    ],
    "settings_outline": [
        "...#.......",
        ".#########.",
        "...#.......",
        "...........",
        ".......#...",
        ".#########.",
        ".......#...",
        "...........",
        "....#......",
        ".#########.",
        "....#......",
    ],
    # Settings (7).
    "appearance": [
        "...#####...",
        "..#..####..",
        ".#...#####.",
        "#....######",
        "#....######",
        "#....######",
        "#....######",
        "#....######",
        ".#...#####.",
        "..#..####..",
        "...#####...",
    ],
    "engine": [
        "..#..#..#..",
        ".#########.",
        "##.......##",
        ".#.......#.",
        ".#..###..#.",
        "##..###..##",
        ".#..###..#.",
        ".#.......#.",
        "##.......##",
        ".#########.",
        "..#..#..#..",
    ],
    "capture": [
        "...#####...",
        "..#.....#..",
        ".#.......#.",
        "#...###...#",
        "#..#####..#",
        "#..#####..#",
        "#..#####..#",
        "#...###...#",
        ".#.......#.",
        "..#.....#..",
        "...#####...",
    ],
    "floppy": [
        ".########..",
        ".#.#..#..#.",
        ".#.#..#..#.",
        ".#.####..#.",
        ".#.......#.",
        ".#.#####.#.",
        ".#.#...#.#.",
        ".#.#...#.#.",
        ".#.#...#.#.",
        ".#########.",
        "...........",
    ],
    "sync": [
        "...#####...",
        "..#.....#.#",
        ".#.......##",
        "#.......###",
        "#..........",
        "...........",
        "..........#",
        "###.......#",
        "##.......#.",
        "#.#.....#..",
        "...#####...",
    ],
    "api": [
        ".....#.....",
        "....###....",
        ".....#.....",
        ".....#.....",
        ".#..###..#.",
        "#####.#####",
        ".#..###..#.",
        ".....#.....",
        ".....#.....",
        "....###....",
        ".....#.....",
    ],
    "about": [
        "...#####...",
        "..#.....#..",
        ".#.......#.",
        "#....#....#",
        "#.........#",
        "#....#....#",
        "#....#....#",
        "#....#....#",
        ".#.......#.",
        "..#.....#..",
        "...#####...",
    ],
    # Navigation, actions and media (18).
    "arrow_back": [
        "...........",
        "...........",
        "....#......",
        "...#.......",
        "..#........",
        ".#########.",
        "..#........",
        "...#.......",
        "....#......",
        "...........",
        "...........",
    ],
    "arrow_forward": [
        "...........",
        "...........",
        "......#....",
        ".......#...",
        "........#..",
        ".#########.",
        "........#..",
        ".......#...",
        "......#....",
        "...........",
        "...........",
    ],
    "chevron_right": [
        "...........",
        "...........",
        "....#......",
        ".....#.....",
        "......#....",
        ".......#...",
        "......#....",
        ".....#.....",
        "....#......",
        "...........",
        "...........",
    ],
    "chevron_down": [
        "...........",
        "...........",
        "...........",
        "..#.....#..",
        "...#...#...",
        "....#.#....",
        ".....#.....",
        "...........",
        "...........",
        "...........",
        "...........",
    ],
    "close": [
        "...........",
        "...........",
        "..#.....#..",
        "...#...#...",
        "....#.#....",
        ".....#.....",
        "....#.#....",
        "...#...#...",
        "..#.....#..",
        "...........",
        "...........",
    ],
    "check": [
        "...........",
        "...........",
        "...........",
        ".........#.",
        "........#..",
        ".......#...",
        ".#....#....",
        "..#..#.....",
        "...##......",
        "...........",
        "...........",
    ],
    "copy": [
        "...........",
        ".######....",
        ".#.........",
        ".#.#######.",
        ".#.#.....#.",
        ".#.#.....#.",
        ".#.#.....#.",
        "...#.....#.",
        "...#.....#.",
        "...#######.",
        "...........",
    ],
    "delete": [
        "...........",
        "....###....",
        ".#########.",
        "..#.....#..",
        "..#.#.#.#..",
        "..#.#.#.#..",
        "..#.#.#.#..",
        "..#.#.#.#..",
        "..#.....#..",
        "..#######..",
        "...........",
    ],
    "calendar": [
        "...........",
        "...#...#...",
        ".#########.",
        ".#.......#.",
        ".#########.",
        ".#.......#.",
        ".#.#.#.#.#.",
        ".#.......#.",
        ".#.#.#...#.",
        ".#########.",
        "...........",
    ],
    "microphone": [
        "...........",
        "....###....",
        "....###....",
        "....###....",
        "....###....",
        "..#.###.#..",
        "..#.....#..",
        "...#####...",
        ".....#.....",
        "...#####...",
        "...........",
    ],
    "keyboard": [
        "...........",
        "...........",
        ".#########.",
        ".#.......#.",
        ".#.#####.#.",
        ".#.......#.",
        ".#..###..#.",
        ".#.......#.",
        ".#########.",
        "...........",
        "...........",
    ],
    "play": [
        "...........",
        "...........",
        "..#........",
        "..###......",
        "..#####....",
        "..#######..",
        "..#####....",
        "..###......",
        "..#........",
        "...........",
        "...........",
    ],
    "pause": [
        "...........",
        "...........",
        "..##...##..",
        "..##...##..",
        "..##...##..",
        "..##...##..",
        "..##...##..",
        "..##...##..",
        "..##...##..",
        "...........",
        "...........",
    ],
    "exposure": [
        "...#####...",
        "..#..####..",
        ".#...#####.",
        "#....######",
        "#....######",
        "#....######",
        "#....######",
        "#....######",
        ".#...#####.",
        "..#..####..",
        "...#####...",
    ],
    "share_markdown": [
        "...........",
        "...........",
        ".#####.....",
        "...#.......",
        "...#..####.",
        "...#...#...",
        "...#...#...",
        "...#...#...",
        "...#...#...",
        "...........",
        "...........",
    ],
    "share_pdf": [
        "...........",
        "..#####....",
        "..#...##...",
        "..#...###..",
        "..#.....#..",
        "..#.###.#..",
        "..#.....#..",
        "..#.###.#..",
        "..#.....#..",
        "..#######..",
        "...........",
    ],
    "share_image": [
        "...........",
        ".#########.",
        ".#.......#.",
        ".#.#.....#.",
        ".#.......#.",
        ".#.....#.#.",
        ".#..#.##.#.",
        ".#.#####.#.",
        ".#########.",
        "...........",
        "...........",
    ],
    "share_upload": [
        "...........",
        ".....#.....",
        "....#.#....",
        "...#.#.#...",
        ".....#.....",
        ".....#.....",
        ".....#.....",
        ".#.......#.",
        ".#########.",
        "...........",
        "...........",
    ],
    "edit": [
        "...........",
        ".......#...",
        "......#.#..",
        ".....#.#.#.",
        "....#...#..",
        "...#...#...",
        "..#...#....",
        ".#...#.....",
        ".#..#......",
        ".###.......",
        "...........",
    ],
}


def center(row: int, col: int) -> tuple[float, float]:
    cx = INSET + (col + 0.5) * STEP
    cy = INSET + (row + 0.5) * STEP
    return cx, cy


def dot_path_data(grid: list[str]) -> str:
    parts: list[str] = []
    diameter = 2 * RADIUS
    for row_index, row in enumerate(grid):
        for col_index, cell in enumerate(row):
            if cell != "#":
                continue
            cx, cy = center(row_index, col_index)
            parts.append(
                f"M{cx - RADIUS:.2f},{cy:.2f}"
                f"a{RADIUS:.2f},{RADIUS:.2f} 0 1,0 {diameter:.2f},0"
                f"a{RADIUS:.2f},{RADIUS:.2f} 0 1,0 -{diameter:.2f},0z"
            )
    return " ".join(parts)


def render_xml(name: str) -> str:
    grid = GRIDS[name]
    return (
        "<vector xmlns:android=\"http://schemas.android.com/apk/res/android\"\n"
        "    android:width=\"24dp\"\n"
        "    android:height=\"24dp\"\n"
        "    android:viewportWidth=\"24\"\n"
        "    android:viewportHeight=\"24\">\n"
        "    <!-- Dot Matrix glyph, generated by scripts/gen_icons.py. -->\n"
        "    <path\n"
        "        android:fillColor=\"#FFFFFF\"\n"
        f"        android:pathData=\"{dot_path_data(grid)}\" />\n"
        "</vector>\n"
    )


def validate_grids() -> None:
    for name, grid in GRIDS.items():
        if len(grid) != CELLS:
            raise SystemExit(f"gen_icons: {name} has {len(grid)} rows, want {CELLS}")
        for index, row in enumerate(grid):
            if len(row) != CELLS:
                raise SystemExit(f"gen_icons: {name} row {index} width {len(row)}, want {CELLS}")
            if any(char not in ".#" for char in row):
                raise SystemExit(f"gen_icons: {name} row {index} has a non-grid character")


def preview() -> None:
    for name in sorted(GRIDS):
        print(f"ic_{name}_dot")
        for row in GRIDS[name]:
            print(f"  {row}")
        print()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate the Dot Matrix 11x11 icon drawables."
    )
    parser.add_argument("--check", action="store_true", help="verify files are current")
    parser.add_argument("--preview", action="store_true", help="print the grids as ASCII")
    args = parser.parse_args(argv)
    validate_grids()
    if args.preview:
        preview()
        return 0

    stale: list[str] = []
    for name in sorted(GRIDS):
        target = DRAWABLE_DIR / f"ic_{name}_dot.xml"
        rendered = render_xml(name)
        if args.check:
            if not target.is_file():
                stale.append(f"{target.name}: missing")
                continue
            if target.read_text(encoding="utf-8") != rendered:
                stale.append(f"{target.name}: drift")
        else:
            target.write_text(rendered, encoding="utf-8")

    if args.check:
        if stale:
            for entry in stale:
                print(f"gen_icons: {entry}", file=sys.stderr)
            print("gen_icons: run python3 scripts/gen_icons.py", file=sys.stderr)
            return 1
        print(f"gen_icons: {len(GRIDS)} dot icons are up to date")
        return 0

    print(f"gen_icons: wrote {len(GRIDS)} dot icons to {DRAWABLE_DIR}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())