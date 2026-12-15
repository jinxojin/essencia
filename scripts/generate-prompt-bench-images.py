#!/usr/bin/env python3
"""Generate the synthetic vision fixtures for prompt bench cases
(scripts/prompt_bench_cases.json). Deterministic text-card renders —
no real screenshots, no personal data. Re-run to regenerate."""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

OUT = Path(__file__).resolve().parent / "prompt_bench_images"
OUT.mkdir(parents=True, exist_ok=True)
SANS = "/usr/share/fonts/TTF/DejaVuSans.ttf"
SANS_B = "/usr/share/fonts/TTF/DejaVuSans-Bold.ttf"

def font(size, bold=False):
    return ImageFont.truetype(SANS_B if bold else SANS, size)

def card(name, bg, draw_fn, size=(900, 1100)):
    img = Image.new("RGB", size, bg)
    draw_fn(ImageDraw.Draw(img), size)
    img.save(OUT / name, optimize=True)
    print("wrote", OUT / name)

def lockscreen(d, size):
    w, h = size
    d.text((w // 2, 180), "12:30", font=font(150, True), fill="#EEEEEE", anchor="mm")
    d.text((w // 2, 320), "SAT, 12 DEC", font=font(52), fill="#BBBBBB", anchor="mm")
    d.text((w // 2, 430), "Heavy rain  15 deg", font=font(52), fill="#BBBBBB", anchor="mm")
    for i, (x, y) in enumerate([(150, 760), (360, 760), (570, 760), (780, 760)]):
        d.rounded_rectangle([x - 70, y - 70, x + 70, y + 70], 36, fill="#2A2A2A")
        d.text((x, y), str(i + 1), font=font(54, True), fill="#888888", anchor="mm")

def todo_list(d, size):
    w, h = size
    d.rounded_rectangle([60, 60, w - 60, h - 60], 28, fill="#F4F1EA")
    d.text((120, 150), "Weekend trip — pack", font=font(58, True), fill="#222222")
    items = ["Tent", "Torch + spare batteries", "Pasta and sauce", "Sunscreen", "Rain jackets"]
    y = 280
    for item in items:
        d.rectangle([120, y, 158, y + 38], outline="#222222", width=4)
        d.text((190, y - 6), item, font=font(46), fill="#222222")
        y += 110

def cafe(d, size):
    w, h = size
    d.rounded_rectangle([60, 60, w - 60, h - 60], 28, fill="#20242A")
    d.text((w // 2, 300), "TEAM LUNCH", font=font(64, True), fill="#F5C400", anchor="mm")
    d.text((w // 2, 460), "Kaiya Cafe", font=font(92, True), fill="#F2F2F2", anchor="mm")
    d.text((w // 2, 620), "Friday 12:30", font=font(60), fill="#CCCCCC", anchor="mm")
    d.text((w // 2, 760), "Bring the quarterly report", font=font(44), fill="#999999", anchor="mm")

card("bench_lockscreen.png", "#101114", lockscreen)
card("bench_todo_list.png", "#888880", todo_list)
card("bench_cafe.png", "#14171C", cafe)
print("done")
