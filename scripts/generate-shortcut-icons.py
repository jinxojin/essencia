"""Rasterize Essencia vector glyphs onto dark rounded tiles for
launcher shortcut icons + widget picker previews (ADR-0097).

The in-app vectors are white-on-transparent (system tint applies
in Compose); untinted on a launcher popup surface they vanish.
Tiles give every launcher a readable icon: ExtraDark surface
(#171717, mirrors EssenciaTokens.ExtraDark.surfaceRaised) tile,
white glyph centered at 62% size.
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


def vector_to_svg(vector_xml: Path) -> str:
    tree = ET.parse(vector_xml)
    root = tree.getroot()
    parts = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">']
    for path in root.iter("path"):
        data = path.get(ANDROID_NS + "pathData")
        fill = path.get(ANDROID_NS + "fillColor", "#00000000")
        stroke = path.get(ANDROID_NS + "strokeColor", "#00000000")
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


def make_tile(glyph_xml: Path, out_path: Path, size_px: int) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    svg = vector_to_svg(glyph_xml)
    glyph_px = round(size_px * 0.62)
    tmp_png = out_path.with_suffix(".glyph.png")
    subprocess.run(
        ["rsvg-convert", "-w", str(glyph_px), "-h", str(glyph_px)],
        input=svg.encode(),
        stdout=open(tmp_png, "wb"),
        check=True,
    )
    glyph = Image.open(tmp_png).convert("RGBA")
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


ICONS = {
    "ic_shortcut_text": RES / "drawable/ic_keyboard.xml",
    "ic_shortcut_voice": RES / "drawable/ic_microphone.xml",
    "ic_shortcut_sync": RES / "drawable/ic_sync.xml",
    "ic_widget_preview_next": RES / "drawable/ic_foryou.xml",
}

for name, glyph in ICONS.items():
    for density_dir, size_px in DENSITIES.items():
        make_tile(glyph, RES / density_dir / f"{name}.png", size_px)
print("done")
