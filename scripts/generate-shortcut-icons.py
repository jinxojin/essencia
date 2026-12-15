"""Rasterize Essencia vector glyphs for launcher shortcut icons +
widget picker previews (ADR-0097).

Shortcut icons — Light: transparent-background BLACK glyphs
(#111111), unchanged (maintainer-approved as-is). Dark
(night): opaque full-bleed `widgetSurface` tiles (#1B1B1B)
with WHITE glyphs. The launcher backgrounds transparent
glyphs with its own WHITE circle in both modes, so a
transparent white glyph vanished on dark theme (field-
verified twice) and a transparent black glyph read
color-identical to Light. The opaque night tile inverts
successfully: the launcher's circle mask clips the
full-bleed tile to a dark circle with a readable white
glyph.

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
# Night shortcut tile fill: EssenciaTokens Dark/ExtraDark
# widgetSurface #1B1B1B (ADR-0097), white glyph on top.
NIGHT_TILE_RGB = (0x1B, 0x1B, 0x1B)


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
    background_rgb=None,
) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    glyph_px = round(size_px * 0.72)
    tmp_png = out_path.with_suffix(".glyph.png")
    glyph = render_glyph(glyph_xml, tmp_png, glyph_px, ink=ink)
    background = (
        background_rgb + (255,) if background_rgb is not None else (0, 0, 0, 0)
    )
    icon = Image.new("RGBA", (size_px, size_px), background)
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
}
PREVIEW_TILES = {
    "ic_widget_preview_next": RES / "drawable/ic_foryou.xml",
}

for name, glyph in SHORTCUT_ICONS.items():
    for density_dir, size_px in DENSITIES.items():
        make_shortcut_icon(glyph, RES / density_dir / f"{name}.png", size_px)
        night_dir = density_dir.replace("drawable-", "drawable-night-")
        make_shortcut_icon(
            glyph,
            RES / night_dir / f"{name}.png",
            size_px,
            ink="#FFFFFF",
            background_rgb=NIGHT_TILE_RGB,
        )
for name, glyph in PREVIEW_TILES.items():
    for density_dir, size_px in DENSITIES.items():
        make_preview_tile(glyph, RES / density_dir / f"{name}.png", size_px)
print("done")
