"""Rasterize Essencia vector glyphs for launcher shortcut icons +
widget picker previews (ADR-0097).

Shortcut icons — Light: transparent-background BLACK glyphs
(#111111), unchanged (maintainer-approved as-is). Dark
(night): the `@drawable/ic_shortcut_*` resources resolve to
ADAPTIVE icons (drawable-night-v26/*.xml) whose background
is `widgetSurface` #1B1B1B and whose foreground is the
white glyph PNGs generated here (`ic_shortcut_*_fg.png`,
transparent, glyph at 36% of the canvas — this launcher
renders adaptive foregrounds larger than their canvas
fraction, so 62% read oversized on device (field-measured
2026-12-15); 36% lands at Light-mode glyph proportions).
The launcher
backgrounds transparent glyphs with its own WHITE circle in
both modes (transparent white vanished, transparent black
read identical to Light), and it SHRINKS plain PNG tiles
into that circle (opaque #1B1B1B PNGs rendered as a small
dark square floating in white — screenshot 2026-12-15).
Adaptive backgrounds fill the masked circle edge-to-edge,
which is what "extend the square background" requires.

Widget preview fallback (pre-API31 previewImage): dark tile with
white glyph, as before.
"""
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

from PIL import Image, ImageDraw

RES = Path(__file__).resolve().parent.parent / "android/app/src/main/res"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
DENSITIES = {
    "drawable-mdpi": 48,
    "drawable-hdpi": 72,
    "drawable-xhdpi": 96,
    "drawable-xxhdpi": 144,
    "drawable-xxxhdpi": 192,
}
TILE_RGB = (0x17, 0x17, 0x17)


def vector_to_svg(vector_xml: Path, ink: str) -> str:
    tree = ET.parse(vector_xml)
    root = tree.getroot()
    parts = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">']
    for path in root.iter("path"):
        data = path.get(ANDROID_NS + "pathData")
        fill = path.get(ANDROID_NS + "fillColor", "#00000000")
        stroke = path.get(ANDROID_NS + "strokeColor", "#00000000")
        if fill == "#FFFFFF":
            fill = ink
        if stroke == "#FFFFFF":
            stroke = ink
        attrs = [f'd="{data}"']
        attrs.append(f'fill="{fill}"')
        if stroke != "#00000000":
            attrs.append(f'stroke="{stroke}"')
            attrs.append(
                f'stroke-width="{path.get(ANDROID_NS + "strokeWidth", "1")}"'
            )
            cap = path.get(ANDROID_NS + "strokeLineCap")
            if cap:
                attrs.append(f'stroke-linecap="{cap}"')
            join = path.get(ANDROID_NS + "strokeLineJoin")
            if join:
                attrs.append(f'stroke-linejoin="{join}"')
        parts.append("<path " + " ".join(attrs) + " />")
    parts.append("</svg>")
    return "".join(parts)


def render_glyph(glyph_xml: Path, out_png: Path, glyph_px: int, ink: str) -> Image.Image:
    subprocess.run(
        ["rsvg-convert", "-w", str(glyph_px), "-h", str(glyph_px)],
        input=vector_to_svg(glyph_xml, ink).encode(),
        stdout=open(out_png, "wb"),
        check=True,
    )
    return Image.open(out_png).convert("RGBA")


def make_shortcut_icon(
    glyph_xml: Path,
    out_path: Path,
    size_px: int,
    ink: str = "#111111",
    glyph_fraction: float = 0.72,
) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    glyph_px = round(size_px * glyph_fraction)
    tmp_png = out_path.with_suffix(".glyph.png")
    glyph = render_glyph(glyph_xml, tmp_png, glyph_px, ink=ink)
    icon = Image.new("RGBA", (size_px, size_px), (0, 0, 0, 0))
    offset = (size_px - glyph_px) // 2
    icon.alpha_composite(glyph, (offset, offset))
    icon.save(out_path)
    tmp_png.unlink()
    print(f"wrote {out_path} ({size_px}px)")


def make_preview_tile(glyph_xml: Path, out_path: Path, size_px: int) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    glyph_px = round(size_px * 0.62)
    tmp_png = out_path.with_suffix(".glyph.png")
    glyph = render_glyph(glyph_xml, tmp_png, glyph_px, ink="#FFFFFF")
    tile = Image.new("RGBA", (size_px, size_px), (0, 0, 0, 0))
    draw = ImageDraw.Draw(tile)
    radius = round(size_px * 0.1875)
    draw.rounded_rectangle(
        [0, 0, size_px - 1, size_px - 1], radius=radius, fill=TILE_RGB + (255,)
    )
    offset = (size_px - glyph_px) // 2
    tile.alpha_composite(glyph, (offset, offset))
    tile.save(out_path)
    tmp_png.unlink()
    print(f"wrote {out_path} ({size_px}px)")


SHORTCUT_ICONS = {
    "ic_shortcut_text": RES / "drawable/ic_keyboard.xml",
    "ic_shortcut_voice": RES / "drawable/ic_microphone.xml",
    "ic_shortcut_sync": RES / "drawable/ic_sync.xml",
    "ic_shortcut_meeting": RES / "drawable/ic_microphone.xml",
}
PREVIEW_TILES = {
    "ic_widget_preview_next": RES / "drawable/ic_foryou.xml",
    "ic_widget_preview_meeting": RES / "drawable/ic_microphone.xml",
}

for name, glyph in SHORTCUT_ICONS.items():
    for density_dir, size_px in DENSITIES.items():
        make_shortcut_icon(glyph, RES / density_dir / f"{name}.png", size_px)
        # Night adaptive foreground: white glyph, transparent bg, in
        # the PLAIN density folders (lint MissingDefaultResource
        # requires a default declaration; these are only referenced
        # from the drawable-night-v26 adaptive XMLs, never in Light).
        make_shortcut_icon(
            glyph,
            RES / density_dir / f"{name}_fg.png",
            size_px,
            ink="#FFFFFF",
            glyph_fraction=0.36,
        )
for name, glyph in PREVIEW_TILES.items():
    for density_dir, size_px in DENSITIES.items():
        make_preview_tile(glyph, RES / density_dir / f"{name}.png", size_px)
print("done")
