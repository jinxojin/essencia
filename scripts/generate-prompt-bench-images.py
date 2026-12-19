#!/usr/bin/env python3
"""Generate synthetic vision fixtures for prompt bench cases
(scripts/prompt_bench_cases.json). Deterministic PIL renders — no real
screenshots, no scraped or copyrighted content, no personal data.

Generates:
  - 3 baseline portrait cards (900x1100) — preserved verbatim for continuity
  - 8 hardened mobile vertical screenshots (720x1560) with status bar & chrome
  - 4 hardened desktop landscape screenshots (1280x720) with browser/IDE chrome

Re-run to regenerate:
  python3 scripts/generate-prompt-bench-images.py
"""
from pathlib import Path
from PIL import Image, ImageDraw, ImageFont

OUT = Path(__file__).resolve().parent / "prompt_bench_images"
OUT.mkdir(parents=True, exist_ok=True)

SANS = "/usr/share/fonts/TTF/DejaVuSans.ttf"
SANS_B = "/usr/share/fonts/TTF/DejaVuSans-Bold.ttf"
MONO = "/usr/share/fonts/TTF/DejaVuSansMono.ttf"
MONO_B = "/usr/share/fonts/TTF/DejaVuSansMono-Bold.ttf"
SERIF = "/usr/share/fonts/TTF/DejaVuSerif.ttf"
SERIF_B = "/usr/share/fonts/TTF/DejaVuSerif-Bold.ttf"

PHONE = (720, 1560)
DESKTOP = (1280, 720)


def font(size, bold=False, mono=False, serif=False):
    if mono:
        path = MONO_B if bold else MONO
    elif serif:
        path = SERIF_B if bold else SERIF
    else:
        path = SANS_B if bold else SANS
    return ImageFont.truetype(path, size)


def save_png(name, img):
    out = OUT / name
    img.save(out, format="PNG", optimize=True, compress_level=9)
    kb = out.stat().st_size / 1024
    print(f"wrote {out.name:42s} {img.size[0]}x{img.size[1]}  {kb:5.1f} KB")


def card(name, bg, draw_fn, size=(900, 1100)):
    img = Image.new("RGB", size, bg)
    draw_fn(ImageDraw.Draw(img), size)
    save_png(name, img)


def wrap_lines(d, text, fnt, max_width):
    words = text.split()
    if not words:
        return []
    lines = []
    cur = words[0]
    for word in words[1:]:
        cand = f"{cur} {word}"
        if d.textlength(cand, font=fnt) <= max_width:
            cur = cand
        else:
            lines.append(cur)
            cur = word
    lines.append(cur)
    return lines


def draw_wrapped(d, xy, text, fnt, fill, max_width, line_gap=8):
    x, y = xy
    ascent, descent = fnt.getmetrics()
    step = ascent + descent + line_gap
    for para in text.split("\n"):
        if not para.strip():
            y += step // 2
            continue
        for line in wrap_lines(d, para, fnt, max_width):
            d.text((x, y), line, font=fnt, fill=fill)
            y += step
    return y


def draw_vertical_gradient(img, top_rgb, bot_rgb):
    w, h = img.size
    px = ImageDraw.Draw(img)
    for y in range(h):
        t = y / max(h - 1, 1)
        r = int(top_rgb[0] + (bot_rgb[0] - top_rgb[0]) * t)
        g = int(top_rgb[1] + (bot_rgb[1] - top_rgb[1]) * t)
        b = int(top_rgb[2] + (bot_rgb[2] - top_rgb[2]) * t)
        px.line([(0, y), (w, y)], fill=(r, g, b))


def draw_phone_status_bar(d, w, dark=True, time_text="9:41"):
    fg = "#E6E8EC" if dark else "#1A1D21"
    bg = "#0E1014" if dark else "#F5F6F8"
    d.rectangle([0, 0, w, 54], fill=bg)
    d.text((34, 27), time_text, font=font(22, bold=True), fill=fg, anchor="lm")
    # Camera punch-hole
    d.ellipse([w // 2 - 11, 16, w // 2 + 11, 38], fill="#050608")
    # Signal bars + 5G + battery
    d.text((w - 138, 27), "5G", font=font(18, bold=True), fill=fg, anchor="rm")
    for idx, bar_h in enumerate((7, 11, 15, 19)):
        bx = w - 122 + idx * 8
        d.rectangle([bx, 36 - bar_h, bx + 5, 36], fill=fg)
    # Battery
    d.rounded_rectangle([w - 76, 17, w - 34, 37], 4, outline=fg, width=2)
    d.rectangle([w - 72, 21, w - 44, 33], fill=fg)
    d.rectangle([w - 33, 23, w - 30, 31], fill=fg)


def draw_phone_nav_bar(d, w, h, dark=True):
    bar_bg = "#0E1014" if dark else "#F5F6F8"
    pill = "#6F7682" if dark else "#9AA1AC"
    d.rectangle([0, h - 38, w, h], fill=bar_bg)
    d.rounded_rectangle([w // 2 - 90, h - 22, w // 2 + 90, h - 14], 4, fill=pill)


def draw_desktop_browser_chrome(d, w, url, tab_title, dark=True):
    title_bg = "#14171D" if dark else "#DFE3E8"
    bar_bg = "#1E222A" if dark else "#F2F4F7"
    tab_bg = "#1E222A" if dark else "#FFFFFF"
    fg = "#E6E8EC" if dark else "#1A1D21"
    muted = "#9AA2B0" if dark else "#5E6673"
    border = "#2D333E" if dark else "#CFD5DE"

    d.rectangle([0, 0, w, 40], fill=title_bg)
    # Window dots
    for i, color in enumerate(("#E56B6F", "#E9C46A", "#68B684")):
        cx = 22 + i * 22
        d.ellipse([cx - 6, 14, cx + 6, 26], fill=color)
    # Active tab
    tab_x1, tab_x2 = 94, 430
    d.rounded_rectangle([tab_x1, 8, tab_x2, 42], 8, fill=tab_bg)
    tab_fnt = font(14, bold=True)
    shown_title = tab_title
    while shown_title and d.textlength(shown_title, font=tab_fnt) > (tab_x2 - tab_x1 - 44):
        shown_title = shown_title[:-1]
    if shown_title != tab_title:
        shown_title = shown_title.rstrip() + "…"
    d.text((112, 24), shown_title, font=tab_fnt, fill=fg, anchor="lm")
    d.text((tab_x2 - 18, 24), "x", font=font(14), fill=muted, anchor="mm")
    # Toolbar + URL bar
    d.rectangle([0, 40, w, 86], fill=bar_bg)
    d.text((22, 63), "<   >   R", font=font(16, bold=True), fill=muted, anchor="lm")
    d.rounded_rectangle([120, 48, w - 190, 78], 14, fill=title_bg if dark else "#FFFFFF", outline=border, width=1)
    d.text((138, 63), url, font=font(14), fill=fg, anchor="lm")
    d.rounded_rectangle([w - 170, 50, w - 98, 76], 6, fill="#2A303B" if dark else "#E4E8EE")
    d.text((w - 134, 63), "Share", font=font(13, bold=True), fill=fg, anchor="mm")
    d.rounded_rectangle([w - 86, 50, w - 20, 76], 6, fill="#2A303B" if dark else "#E4E8EE")
    d.text((w - 53, 63), "Menu", font=font(13), fill=muted, anchor="mm")
    d.line([(0, 86), (w, 86)], fill=border, width=1)


# ---------------------------------------------------------------------------
# Baseline fixtures (preserved verbatim)
# ---------------------------------------------------------------------------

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


# ---------------------------------------------------------------------------
# Hardened content (original, deterministic, copyright-safe)
# ---------------------------------------------------------------------------

REDDIT_TITLE = "Bramble 0.9 released — zero-GC systems language with deterministic builds"
REDDIT_PARAS = [
    "We just tagged Bramble 0.9 after fourteen months of open-source development. "
    "The compiler replaces trace-based garbage collection with arena regions checked at "
    "compile time, cutting tail latency spikes in packet routers and audio engines.",
    "Highlights in 0.9 include hermetic cross-compilation for Linux and Android ARM64, "
    "a built-in fuzzing harness, and incremental builds that drop clean CI time by 38% "
    "on a 6-core laptop. Standard library packages are pinned with SHA-256 lockfiles.",
    "The migration guide walks through replacing legacy heap handles with scoped regions "
    "without rewriting public module APIs. Prebuilt binaries and benchmark harnesses ship "
    "under the Apache-2.0 license on our code forge.",
]
REDDIT_COMMENTS = [
    ("u/k_halvorsen", "Tested on our telemetry daemon — p99 dropped from 18ms to 2.4ms."),
    ("u/m_takahashi", "Does the ARM64 target emit static binaries without musl glue?"),
]

NEWS_HEADLINE = "Nordic Grid Cuts Peak Winter Load by 18% With Battery Peakers"
NEWS_BYLINE = "By Hanna Lindstrom  |  Updated Dec 19, 2026  |  Energy Desk"
NEWS_PARAS = [
    "Regional grid operators across southern Sweden and eastern Norway reduced peak winter "
    "electricity demand by 18 percent this week after bringing 1.4 gigawatts of utility-scale "
    "iron-air battery peakers online ahead of the December cold snap.",
    "Dispatch engineers said the installations charge during overnight wind surpluses and "
    "release stored power between 17:00 and 20:00, displacing gas turbines that previously "
    "covered evening surges. Wholesale spot prices dipped 11 percent during the test window.",
    "Two coastal substations in Bergen and Malmo are slated for phase-two expansion next spring "
    "once automated telemetry audits conclude.",
]
NEWS_RELATED = [
    "Heat-pump demand response hits 420,000 homes",
    "Offshore cable link passes winter icing trials",
    "How municipal utilities price evening storage",
]

MODEL_CARDS = [
    ("Kestrel-Flux-2.5-Base", "2.5B  |  BF16 / Q4_K_M  |  142k downloads", "General multimodal weights with 32k context."),
    ("Kestrel-Flux-2.5-Turbo", "2.5B  |  FP8 / Q6_K  |  96k downloads", "Distilled 4-step checkpoint for low-latency rigs."),
    ("Kestrel-Flux-VAE", "180M  |  F16  |  61k downloads", "Shared image encoder tuned for crisp UI glyphs."),
    ("kestrel-eval-suite", "Python  |  MIT  |  19k downloads", "Deterministic harness for OCR and chart benchmarks."),
]

CHECKLIST_TITLE = "Essencia mobile — 0.3.2 release verification"
CHECKLIST_ITEMS = [
    (True, "Vision gate 3-class check on dark screenshots"),
    (False, "Verify OCR-seeded Whisper on Snapdragon 7s"),
    (False, "Test Restore image pill after lockscreen discard"),
    (False, "Check Share Card PDF margins on long notes"),
]


# ---------------------------------------------------------------------------
# Mobile vertical fixtures (720x1560)
# ---------------------------------------------------------------------------

def mobile_reddit_dense():
    w, h = PHONE
    img = Image.new("RGB", PHONE, "#0B0D11")
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=True)

    # Browser URL bar
    d.rectangle([0, 54, w, 126], fill="#161A22")
    d.rounded_rectangle([24, 66, w - 92, 114], 22, fill="#0B0D11", outline="#2E3543", width=1)
    d.text((48, 90), "forum.dev/r/systemsdev/bramble_09", font=font(20), fill="#C9D1DC", anchor="lm")
    d.text((w - 50, 90), "3", font=font(20, bold=True), fill="#C9D1DC", anchor="mm")
    d.rounded_rectangle([w - 68, 74, w - 32, 106], 6, outline="#8A94A6", width=2)

    # App header
    d.rectangle([0, 126, w, 198], fill="#11151C")
    d.ellipse([26, 140, 70, 184], fill="#E05A2B")
    d.text((48, 162), "r/", font=font(20, bold=True), fill="#FFFFFF", anchor="mm")
    d.text((86, 152), "r/systemsdev", font=font(23, bold=True), fill="#F2F4F8", anchor="lm")
    d.text((86, 178), "Posted by u/bramble_team  •  3h ago", font=font(17), fill="#8B94A4", anchor="lm")
    d.rounded_rectangle([w - 134, 142, w - 28, 182], 20, fill="#2A62FF")
    d.text((w - 81, 162), "Join", font=font(20, bold=True), fill="#FFFFFF", anchor="mm")

    # Flair + Post title + body
    d.rounded_rectangle([28, 220, 158, 254], 14, fill="#23304A")
    d.text((93, 237), "Release", font=font(18, bold=True), fill="#8DB4FF", anchor="mm")
    y = draw_wrapped(d, (28, 274), REDDIT_TITLE, font(32, bold=True), "#F5F7FA", w - 56, line_gap=10)
    y += 18
    for para in REDDIT_PARAS:
        y = draw_wrapped(d, (28, y), para, font(23), "#CFD6E2", w - 56, line_gap=9)
        y += 20

    # Action chrome bar
    d.rounded_rectangle([24, y + 6, 214, y + 60], 26, fill="#1B2029", outline="#303846", width=1)
    d.text((119, y + 33), "^ Upvote 412 v", font=font(20, bold=True), fill="#E4E8F0", anchor="mm")
    d.rounded_rectangle([230, y + 6, 360, y + 60], 26, fill="#1B2029", outline="#303846", width=1)
    d.text((295, y + 33), "67", font=font(20), fill="#C9D1DC", anchor="mm")
    d.rounded_rectangle([376, y + 6, 514, y + 60], 26, fill="#1B2029", outline="#303846", width=1)
    d.text((445, y + 33), "Share", font=font(20), fill="#C9D1DC", anchor="mm")
    d.rounded_rectangle([530, y + 6, 692, y + 60], 26, fill="#1B2029", outline="#303846", width=1)
    d.text((611, y + 33), "Save", font=font(20), fill="#C9D1DC", anchor="mm")

    # Comments section chrome
    y += 90
    d.line([(24, y), (w - 24, y)], fill="#232834", width=2)
    y += 18
    d.text((28, y), "Sort: Best   |   Collapse threads", font=font(18), fill="#7E8797")
    y += 38
    for author, body in REDDIT_COMMENTS:
        d.text((28, y), author, font=font(19, bold=True), fill="#9FB0CC")
        y += 30
        y = draw_wrapped(d, (28, y), body, font(21), "#B8C1CF", w - 56, line_gap=7)
        y += 26

    draw_phone_nav_bar(d, w, h, dark=True)
    save_png("bench_reddit_dense.png", img)


def mobile_news_headline():
    w, h = PHONE
    img = Image.new("RGB", PHONE, "#FFFFFF")
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=False)

    # Masthead
    d.rectangle([0, 54, w, 128], fill="#F7F8FA")
    d.text((28, 91), "NORTHERN DISPATCH", font=font(26, bold=True, serif=True), fill="#14213D", anchor="lm")
    d.text((w - 28, 91), "Subscribe", font=font(19, bold=True), fill="#C81D25", anchor="rm")
    d.line([(0, 128), (w, 128)], fill="#D8DDE5", width=2)

    # Category + Headline + Byline
    d.text((28, 156), "ENERGY & INFRASTRUCTURE", font=font(17, bold=True), fill="#C81D25")
    y = draw_wrapped(d, (28, 190), NEWS_HEADLINE, font(36, bold=True, serif=True), "#111318", w - 56, line_gap=10)
    y += 12
    d.text((28, y), NEWS_BYLINE, font=font(17), fill="#5E6673")
    y += 36
    d.line([(28, y), (w - 28, y)], fill="#E2E6EC", width=1)
    y += 22

    # Article body
    for para in NEWS_PARAS:
        y = draw_wrapped(d, (28, y), para, font(23, serif=True), "#20242C", w - 56, line_gap=10)
        y += 22

    # Related links box
    d.rounded_rectangle([28, y + 6, w - 28, y + 216], 14, fill="#F3F5F8", outline="#DCE1E8", width=1)
    d.text((48, y + 28), "RELATED LINKS", font=font(17, bold=True), fill="#4E5866")
    ry = y + 64
    for rel in NEWS_RELATED:
        d.text((48, ry), f"•  {rel}", font=font(20, bold=True), fill="#14213D")
        ry += 46

    # Cookie / subscribe banner at bottom
    d.rectangle([0, h - 220, w, h - 38], fill="#141922")
    draw_wrapped(
        d,
        (28, h - 200),
        "We use cookies to personalize ads and measure readership. Accept all or manage settings.",
        font(19),
        "#D6DCE6",
        w - 56,
        line_gap=6,
    )
    d.rounded_rectangle([28, h - 108, 340, h - 58], 10, fill="#C81D25")
    d.text((184, h - 83), "Accept Cookies", font=font(20, bold=True), fill="#FFFFFF", anchor="mm")
    d.rounded_rectangle([360, h - 108, w - 28, h - 58], 10, outline="#8A94A6", width=2)
    d.text(((360 + w - 28) // 2, h - 83), "Subscribe $4/mo", font=font(20, bold=True), fill="#F2F4F8", anchor="mm")

    draw_phone_nav_bar(d, w, h, dark=False)
    save_png("bench_news_headline.png", img)


def mobile_model_listing():
    w, h = PHONE
    img = Image.new("RGB", PHONE, "#0D1117")
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=True)

    # Top hub bar
    d.rectangle([0, 54, w, 122], fill="#161B22")
    d.text((28, 88), "ModelHub", font=font(25, bold=True), fill="#F0F6FC", anchor="lm")
    d.rounded_rectangle([w - 170, 68, w - 28, 108], 18, fill="#21262D", outline="#30363D", width=1)
    d.text((w - 99, 88), "Upvote 54 +44", font=font(18, bold=True), fill="#E6EDF3", anchor="mm")

    # Collection header
    d.text((28, 152), "COLLECTIONS / OPEN-VISION", font=font(17, bold=True), fill="#8B949E")
    d.text((28, 184), "Kestrel-Flux 2.5", font=font(40, bold=True), fill="#F0F6FC")
    y = draw_wrapped(
        d,
        (28, 240),
        "Curated checkpoints, distilled variants, and OCR evaluation suites for Kestrel-Flux 2.5.",
        font(22),
        "#9DA7B3",
        w - 56,
        line_gap=8,
    )

    # Filter & Sort chrome
    y += 18
    d.rounded_rectangle([28, y, 456, y + 54], 10, fill="#0D1117", outline="#30363D", width=2)
    d.text((48, y + 27), "Filter by name", font=font(20), fill="#6E7681", anchor="lm")
    d.rounded_rectangle([472, y, w - 28, y + 54], 10, fill="#21262D", outline="#30363D", width=1)
    d.text(((472 + w - 28) // 2, y + 27), "Sort: Collection", font=font(19, bold=True), fill="#E6EDF3", anchor="mm")
    y += 78

    # 4 repo cards
    for name, meta, desc in MODEL_CARDS:
        d.rounded_rectangle([28, y, w - 28, y + 178], 14, fill="#161B22", outline="#30363D", width=2)
        d.rounded_rectangle([48, y + 22, 130, y + 50], 12, fill="#1F3B2D")
        d.text((89, y + 36), "Model", font=font(16, bold=True), fill="#56D364", anchor="mm")
        d.text((48, y + 66), name, font=font(27, bold=True), fill="#58A6FF")
        d.text((48, y + 104), meta, font=font(18, mono=True), fill="#8B949E")
        draw_wrapped(d, (48, y + 136), desc, font(19), "#C9D1D9", w - 96, line_gap=4)
        y += 200

    # Pagination chrome
    d.rounded_rectangle([28, y + 16, w - 28, y + 72], 12, fill="#161B22", outline="#30363D", width=1)
    d.text((w // 2, y + 44), "< Prev   Page 1 of 3   Next >", font=font(19), fill="#8B949E", anchor="mm")

    draw_phone_nav_bar(d, w, h, dark=True)
    save_png("bench_model_listing.png", img)


def mobile_dark_checklist_essencia():
    w, h = PHONE
    img = Image.new("RGB", PHONE, "#12151B")
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=True)

    # Terminal / IDE header
    d.rectangle([0, 54, w, 128], fill="#1A1F28")
    d.text((28, 91), "essencia-mobile  /  checklist.md", font=font(22, bold=True, mono=True), fill="#E6EDF3", anchor="lm")
    d.rounded_rectangle([w - 130, 72, w - 28, 110], 8, fill="#2A313E")
    d.text((w - 79, 91), "main", font=font(18, mono=True), fill="#79C0FF", anchor="mm")

    d.text((28, 164), CHECKLIST_TITLE, font=font(25, bold=True), fill="#F5C400")
    d.text((28, 206), "Updated 10m ago  •  target: arm64-v8a release", font=font(18, mono=True), fill="#8B949E")

    # Checklist rows
    y = 266
    for done, item in CHECKLIST_ITEMS:
        d.rounded_rectangle([28, y, w - 28, y + 124], 14, fill="#1A1F28", outline="#2F3746", width=2)
        box_fill = "#2EA043" if done else "#12151B"
        box_out = "#2EA043" if done else "#F5C400"
        d.rounded_rectangle([52, y + 40, 92, y + 80], 8, fill=box_fill, outline=box_out, width=3)
        if done:
            d.text((72, y + 60), "X", font=font(24, bold=True), fill="#FFFFFF", anchor="mm")
        draw_wrapped(d, (116, y + 32), item, font(24, bold=not done), "#E6EDF3" if not done else "#9DA7B3", w - 168, line_gap=6)
        y += 146

    # Terminal pane below
    y += 28
    d.rounded_rectangle([28, y, w - 28, y + 420], 14, fill="#0A0C10", outline="#2F3746", width=2)
    d.rectangle([28, y, w - 28, y + 48], fill="#1C212A")
    d.text((48, y + 24), "TERMINAL  —  cargo test", font=font(18, bold=True, mono=True), fill="#8B949E", anchor="lm")
    term_lines = [
        ("$ cargo test -p essencia-inference", "#79C0FF"),
        ("running 79 tests", "#8B949E"),
        ("test pipeline::vision_gate ... ok", "#56D364"),
        ("test pipeline::ocr_seed_whisper ... ok", "#56D364"),
        ("test extraction::salvage_ws ... ok", "#56D364"),
        ("test result: ok. 79 passed; 0 failed", "#56D364"),
        ("$ adb mdns services", "#79C0FF"),
        ("adb-00143154  192.168.0.164:39997", "#E6EDF3"),
    ]
    ty = y + 72
    for line, color in term_lines:
        d.text((48, ty), line, font=font(19, mono=True), fill=color)
        ty += 42

    draw_phone_nav_bar(d, w, h, dark=True)
    save_png("bench_dark_checklist_essencia.png", img)


def mobile_receipt_code():
    w, h = PHONE
    img = Image.new("RGB", PHONE, "#ECEFF4")
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=False)

    # App header
    d.rectangle([0, 54, w, 126], fill="#14213D")
    d.text((34, 90), "HARBORLINE RAIL", font=font(25, bold=True), fill="#FFFFFF", anchor="lm")
    d.text((w - 34, 90), "Confirmed", font=font(19, bold=True), fill="#8CE99A", anchor="rm")

    # Main ticket card
    d.rounded_rectangle([32, 168, w - 32, 1260], 22, fill="#FFFFFF", outline="#CBD2DD", width=2)
    d.text((w // 2, 232), "BOOKING CONFIRMATION", font=font(22, bold=True), fill="#5E6673", anchor="mm")
    d.rounded_rectangle([120, 274, w - 120, 366], 16, fill="#14213D")
    d.text((w // 2, 320), "BK-9482-X", font=font(48, bold=True, mono=True), fill="#F5C400", anchor="mm")

    d.line([(68, 412), (w - 68, 412)], fill="#DCE1E8", width=2)
    rows = [
        ("Departure", "Tue 22 Dec  •  14:35"),
        ("Station", "North Terminal, 214 Dock Rd"),
        ("Platform / Seat", "Platform 7  •  Car 3, Seat 14A"),
        ("Destination", "Port Harbor Express"),
        ("Passenger", "1 Adult — Flexi Fare"),
        ("Subtotal", "$62.00"),
        ("Tax & Fee", "$6.40"),
        ("TOTAL PAID", "$68.40"),
    ]
    ry = 446
    for idx, (label, val) in enumerate(rows):
        is_total = idx == len(rows) - 1
        if is_total:
            d.line([(68, ry - 12), (w - 68, ry - 12)], fill="#14213D", width=2)
        d.text((68, ry), label, font=font(21, bold=is_total), fill="#5E6673" if not is_total else "#111318")
        d.text((w - 68, ry), val, font=font(22 if is_total else 21, bold=True, mono=is_total), fill="#111318", anchor="ra")
        ry += 62

    # Deterministic QR-like block
    qx, qy, qsize = w // 2 - 110, 968, 220
    d.rectangle([qx - 10, qy - 10, qx + qsize + 10, qy + qsize + 10], outline="#14213D", width=4)
    cell = qsize // 11
    for r in range(11):
        for c in range(11):
            corner = (r < 3 and c < 3) or (r < 3 and c >= 8) or (r >= 8 and c < 3)
            if corner or ((r * 7 + c * 13 + r * c) % 3 == 0):
                d.rectangle([qx + c * cell, qy + r * cell, qx + (c + 1) * cell - 1, qy + (r + 1) * cell - 1], fill="#14213D")
    d.text((w // 2, 1222), "Scan at Platform 7 gate", font=font(19), fill="#5E6673", anchor="mm")

    draw_phone_nav_bar(d, w, h, dark=False)
    save_png("bench_receipt_code.png", img)


def mobile_homescreen_widgets():
    w, h = PHONE
    img = Image.new("RGB", PHONE)
    draw_vertical_gradient(img, (24, 34, 62), (16, 20, 32))
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=True, time_text="10:15")

    # Clock + Weather widgets row
    d.rounded_rectangle([32, 118, 344, 328], 32, fill="#222C45", outline="#3A4A70", width=2)
    d.text((188, 208), "10:15", font=font(76, bold=True), fill="#F2F5FA", anchor="mm")
    d.text((188, 276), "SAT, DEC 19", font=font(21, bold=True), fill="#A6B4D0", anchor="mm")

    d.rounded_rectangle([372, 118, w - 32, 328], 32, fill="#222C45", outline="#3A4A70", width=2)
    d.ellipse([416, 166, 476, 226], fill="#F5C400")
    d.text((588, 198), "14°", font=font(68, bold=True), fill="#F2F5FA", anchor="mm")
    d.text((530, 274), "Partly Cloudy", font=font(22), fill="#A6B4D0", anchor="mm")

    # Search bar
    d.rounded_rectangle([32, 366, w - 32, 434], 34, fill="#2B3448", outline="#445270", width=1)
    d.text((68, 400), "Search apps & web", font=font(23), fill="#B8C4DA", anchor="lm")

    # Small task widget
    d.rounded_rectangle([32, 478, w - 32, 650], 28, fill="#1E2638", outline="#3A4A70", width=2)
    d.text((62, 514), "TODAY", font=font(18, bold=True), fill="#F5C400")
    d.text((62, 556), "○  Water ferns", font=font(25), fill="#E9EEF7")
    d.text((62, 602), "○  Pay rent", font=font(25), fill="#E9EEF7")

    # App icon grid (4x2)
    app_names = ["Phone", "Mail", "Camera", "Maps", "Clock", "Notes", "Music", "Files"]
    app_colors = ["#38A169", "#3182CE", "#718096", "#DD6B20", "#805AD5", "#D69E2E", "#D53F8C", "#319795"]
    for idx, (label, col) in enumerate(zip(app_names, app_colors)):
        r, c = divmod(idx, 4)
        cx = 104 + c * 170
        cy = 830 + r * 190
        d.rounded_rectangle([cx - 52, cy - 52, cx + 52, cy + 52], 26, fill=col)
        d.text((cx, cy), label[0], font=font(42, bold=True), fill="#FFFFFF", anchor="mm")
        d.text((cx, cy + 76), label, font=font(20), fill="#DCE3F0", anchor="mm")

    # Dock
    d.rounded_rectangle([40, h - 190, w - 40, h - 68], 40, fill="#1C2334", outline="#374563", width=1)
    for c, col in enumerate(("#38A169", "#3182CE", "#D69E2E", "#E53E3E")):
        cx = 135 + c * 150
        cy = h - 129
        d.ellipse([cx - 38, cy - 38, cx + 38, cy + 38], fill=col)

    draw_phone_nav_bar(d, w, h, dark=True)
    save_png("bench_homescreen_widgets.png", img)


def mobile_lockscreen_notifs():
    w, h = PHONE
    img = Image.new("RGB", PHONE)
    draw_vertical_gradient(img, (18, 22, 34), (10, 11, 16))
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=True, time_text="10:42")

    # Lock icon + clock + date + weather
    d.rounded_rectangle([w // 2 - 14, 114, w // 2 + 14, 140], 5, fill="#C4CAD6")
    d.arc([w // 2 - 10, 96, w // 2 + 10, 122], start=180, end=0, fill="#C4CAD6", width=4)
    d.text((w // 2, 260), "10:42", font=font(150, bold=True), fill="#F2F4F8", anchor="mm")
    d.text((w // 2, 368), "SAT, 19 DEC", font=font(34, bold=True), fill="#BCC4D4", anchor="mm")
    d.text((w // 2, 422), "9°  Light drizzle", font=font(28), fill="#97A1B4", anchor="mm")

    # 2 generic notification previews
    notifs = [
        ("Calendar", "14:50", "Dentist sync 15:00 — Downtown Clinic"),
        ("Messages", "2m", "Alex: on my way, grabbing coffee first"),
    ]
    ny = 760
    for app, ts, msg in notifs:
        d.rounded_rectangle([32, ny, w - 32, ny + 132], 24, fill="#222735", outline="#3A4256", width=1)
        d.ellipse([54, ny + 26, 86, ny + 58], fill="#5E7CE2" if app == "Calendar" else "#48BB78")
        d.text((100, ny + 42), app, font=font(21, bold=True), fill="#E4E8F0", anchor="lm")
        d.text((w - 58, ny + 42), ts, font=font(18), fill="#8D97AA", anchor="rm")
        draw_wrapped(d, (54, ny + 72), msg, font(22), "#C8D0DF", w - 108, line_gap=4)
        ny += 156

    # Bottom shortcuts
    for cx in (96, w - 96):
        d.ellipse([cx - 38, h - 156, cx + 38, h - 80], fill="#222735", outline="#3D465C", width=2)
    d.text((96, h - 118), "FL", font=font(20, bold=True), fill="#DCE3F0", anchor="mm")
    d.text((w - 96, h - 118), "CAM", font=font(17, bold=True), fill="#DCE3F0", anchor="mm")

    draw_phone_nav_bar(d, w, h, dark=True)
    save_png("bench_lockscreen_notifs.png", img)


def mobile_chat_thread():
    w, h = PHONE
    img = Image.new("RGB", PHONE, "#0E1117")
    d = ImageDraw.Draw(img)
    draw_phone_status_bar(d, w, dark=True)

    # Header
    d.rectangle([0, 54, w, 134], fill="#171C26")
    d.ellipse([28, 72, 72, 116], fill="#3B82F6")
    d.text((50, 94), "D", font=font(24, bold=True), fill="#FFFFFF", anchor="mm")
    d.text((88, 84), "#design-ops", font=font(25, bold=True), fill="#F2F4F8", anchor="lm")
    d.text((88, 112), "Sam, Maya, You  •  active", font=font(17), fill="#8B94A4", anchor="lm")

    messages = [
        (False, "Sam", "14:12", "Morning! Coffee downstairs was great today."),
        (True, "You", "14:14", "Agreed, finally tried the oat cortado."),
        (False, "Sam", "14:18", "Quick one: can you send the invoice PDF to Maya by Friday 3pm?"),
        (False, "Sam", "14:19", "Finance needs it signed before the monthly close."),
        (True, "You", "14:20", "Sure, checking the final layout and numbers now."),
    ]
    y = 178
    for mine, sender, ts, body in messages:
        max_bw = 500
        lines = wrap_lines(d, body, font(24), max_bw - 44)
        bh = 56 + len(lines) * 34
        if mine:
            bx1 = w - 28 - max_bw
            bx2 = w - 28
            fill = "#1F3B66"
            outline = "#365B96"
        else:
            bx1 = 28
            bx2 = 28 + max_bw
            fill = "#1B212C"
            outline = "#2F3847"
        d.rounded_rectangle([bx1, y, bx2, y + bh], 20, fill=fill, outline=outline, width=1)
        d.text((bx1 + 22, y + 24), f"{sender}  •  {ts}", font=font(17, bold=True), fill="#9BB0CC", anchor="lm")
        draw_wrapped(d, (bx1 + 22, y + 46), body, font(24), "#F0F4FA", max_bw - 44, line_gap=8)
        y += bh + 24

    # Composer bar
    d.rectangle([0, h - 118, w, h - 38], fill="#171C26")
    d.rounded_rectangle([24, h - 102, w - 120, h - 54], 24, fill="#0E1117", outline="#303846", width=1)
    d.text((48, h - 78), "Message #design-ops", font=font(21), fill="#6E7681", anchor="lm")
    d.rounded_rectangle([w - 104, h - 102, w - 24, h - 54], 24, fill="#2A62FF")
    d.text((w - 64, h - 78), "Send", font=font(19, bold=True), fill="#FFFFFF", anchor="mm")

    draw_phone_nav_bar(d, w, h, dark=True)
    save_png("bench_chat_thread.png", img)


# ---------------------------------------------------------------------------
# Desktop landscape fixtures (1280x720)
# ---------------------------------------------------------------------------

def desktop_reddit_dense():
    w, h = DESKTOP
    img = Image.new("RGB", DESKTOP, "#0B0D11")
    d = ImageDraw.Draw(img)
    draw_desktop_browser_chrome(d, w, "https://forum.dev/r/systemsdev/comments/bramble_09", "Bramble 0.9 released - r/systemsdev", dark=True)

    # Left rail
    d.rectangle([0, 86, 210, h], fill="#11151C")
    d.line([(210, 86), (210, h)], fill="#232834", width=1)
    for idx, label in enumerate(("Home", "Popular", "Explore", "r/systemsdev", "r/rust", "r/compilers")):
        ry = 122 + idx * 42
        if label == "r/systemsdev":
            d.rounded_rectangle([14, ry - 14, 196, ry + 20], 8, fill="#1F293B")
        d.text((28, ry + 3), label, font=font(16, bold=(label == "r/systemsdev")), fill="#E6EDF3" if idx < 4 else "#8B94A4", anchor="lm")

    # Right sidebar
    d.rounded_rectangle([960, 108, w - 24, 420], 12, fill="#141821", outline="#28303E", width=1)
    d.text((982, 138), "r/systemsdev", font=font(18, bold=True), fill="#F2F4F8")
    d.text((982, 168), "42.1k members  •  318 online", font=font(14), fill="#8B94A4")
    d.rounded_rectangle([982, 200, w - 46, 238], 18, fill="#2A62FF")
    d.text(((982 + w - 46) // 2, 219), "Join", font=font(16, bold=True), fill="#FFFFFF", anchor="mm")
    draw_wrapped(d, (982, 260), "Systems programming, compilers, runtimes, and deterministic build tooling.", font(15), "#A8B1C0", w - 1028, line_gap=6)
    d.text((982, 344), "Sort: Best   |   Filter: Release", font=font(14), fill="#7E8797")

    # Main post card
    d.rounded_rectangle([238, 108, 932, 694], 12, fill="#11151C", outline="#28303E", width=1)
    d.text((264, 134), "r/systemsdev  •  Posted by u/bramble_team  •  3h ago", font=font(15), fill="#8B94A4")
    d.rounded_rectangle([796, 122, 906, 152], 14, fill="#23304A")
    d.text((851, 137), "Release", font=font(14, bold=True), fill="#8DB4FF", anchor="mm")
    y = draw_wrapped(d, (264, 166), REDDIT_TITLE, font(25, bold=True), "#F5F7FA", 640, line_gap=6)
    y += 10
    for para in REDDIT_PARAS:
        y = draw_wrapped(d, (264, y), para, font(16), "#CFD6E2", 640, line_gap=6)
        y += 10
    # Action bar
    d.rounded_rectangle([264, y + 6, 412, y + 44], 19, fill="#1B2029", outline="#303846", width=1)
    d.text((338, y + 25), "^ Upvote 412 v", font=font(15, bold=True), fill="#E4E8F0", anchor="mm")
    d.rounded_rectangle([426, y + 6, 540, y + 44], 19, fill="#1B2029", outline="#303846", width=1)
    d.text((483, y + 25), "67 Replies", font=font(15), fill="#C9D1DC", anchor="mm")
    d.rounded_rectangle([554, y + 6, 650, y + 44], 19, fill="#1B2029", outline="#303846", width=1)
    d.text((602, y + 25), "Share", font=font(15), fill="#C9D1DC", anchor="mm")
    d.text((264, y + 62), "u/k_halvorsen: p99 dropped from 18ms to 2.4ms on our telemetry daemon.", font=font(14), fill="#9AA4B4")

    save_png("bench_desktop_reddit_dense.png", img)


def desktop_news_headline():
    w, h = DESKTOP
    img = Image.new("RGB", DESKTOP, "#FFFFFF")
    d = ImageDraw.Draw(img)
    draw_desktop_browser_chrome(d, w, "https://northerndispatch.example/energy/nordic-battery-peakers", "Nordic Grid Cuts Peak Winter Load", dark=False)

    # Masthead bar
    d.rectangle([0, 86, w, 140], fill="#F7F8FA")
    d.text((40, 113), "NORTHERN DISPATCH", font=font(24, bold=True, serif=True), fill="#14213D", anchor="lm")
    d.text((360, 113), "Energy    Policy    Markets    Climate    Archive", font=font(15), fill="#5E6673", anchor="lm")
    d.rounded_rectangle([w - 170, 96, w - 40, 130], 6, fill="#C81D25")
    d.text((w - 105, 113), "Subscribe", font=font(15, bold=True), fill="#FFFFFF", anchor="mm")
    d.line([(0, 140), (w, 140)], fill="#D8DDE5", width=2)

    # Main column
    d.text((48, 162), "ENERGY & INFRASTRUCTURE", font=font(14, bold=True), fill="#C81D25")
    y = draw_wrapped(d, (48, 186), NEWS_HEADLINE, font(32, bold=True, serif=True), "#111318", 820, line_gap=8)
    d.text((48, y + 6), NEWS_BYLINE, font=font(15), fill="#5E6673")
    y += 40
    # 2-column body
    col_w = 392
    draw_wrapped(d, (48, y), NEWS_PARAS[0] + "\n\n" + NEWS_PARAS[2], font(17, serif=True), "#20242C", col_w, line_gap=7)
    draw_wrapped(d, (476, y), NEWS_PARAS[1], font(17, serif=True), "#20242C", col_w, line_gap=7)

    # Right sidebar
    d.rounded_rectangle([910, 164, w - 40, 460], 10, fill="#F3F5F8", outline="#DCE1E8", width=1)
    d.text((934, 188), "RELATED STORIES", font=font(14, bold=True), fill="#4E5866")
    ry = 224
    for rel in NEWS_RELATED:
        ry = draw_wrapped(d, (934, ry), f"•  {rel}", font(16, bold=True), "#14213D", w - 1002, line_gap=5)
        ry += 18

    # Cookie bar
    d.rectangle([0, h - 76, w, h], fill="#141922")
    d.text((48, h - 38), "We use cookies to personalize ads and measure readership.", font=font(16), fill="#D6DCE6", anchor="lm")
    d.rounded_rectangle([w - 350, h - 58, w - 200, h - 18], 8, fill="#C81D25")
    d.text((w - 275, h - 38), "Accept Cookies", font=font(15, bold=True), fill="#FFFFFF", anchor="mm")
    d.rounded_rectangle([w - 184, h - 58, w - 40, h - 18], 8, outline="#8A94A6", width=1)
    d.text((w - 112, h - 38), "Manage", font=font(15), fill="#F2F4F8", anchor="mm")

    save_png("bench_desktop_news_headline.png", img)


def desktop_model_listing():
    w, h = DESKTOP
    img = Image.new("RGB", DESKTOP, "#0D1117")
    d = ImageDraw.Draw(img)
    draw_desktop_browser_chrome(d, w, "https://modelhub.example/collections/kestrel-flux-2-5", "Kestrel-Flux 2.5 - ModelHub", dark=True)

    # Left filter rail
    d.rectangle([0, 86, 260, h], fill="#12171F")
    d.line([(260, 86), (260, h)], fill="#30363D", width=1)
    d.text((28, 120), "Filter by name", font=font(15, bold=True), fill="#8B949E")
    d.rounded_rectangle([24, 148, 236, 188], 8, fill="#0D1117", outline="#30363D", width=2)
    d.text((40, 168), "Search models...", font=font(15), fill="#6E7681", anchor="lm")
    d.text((28, 224), "Sort: Collection", font=font(15, bold=True), fill="#E6EDF3")
    for idx, chip in enumerate(("Tasks: Vision", "Library: GGUF", "License: Apache-2.0", "Quant: Q4_K_M")):
        d.rounded_rectangle([24, 260 + idx * 42, 236, 292 + idx * 42], 8, fill="#21262D")
        d.text((38, 276 + idx * 42), chip, font=font(14), fill="#C9D1D9", anchor="lm")

    # Header
    d.text((296, 118), "COLLECTIONS / OPEN-VISION", font=font(14, bold=True), fill="#8B949E")
    d.text((296, 144), "Kestrel-Flux 2.5", font=font(36, bold=True), fill="#F0F6FC")
    d.rounded_rectangle([w - 208, 134, w - 40, 174], 18, fill="#21262D", outline="#30363D", width=1)
    d.text((w - 124, 154), "Upvote 54 +44", font=font(16, bold=True), fill="#E6EDF3", anchor="mm")
    d.text((296, 194), "Curated checkpoints, distilled variants, and OCR evaluation suites for Kestrel-Flux 2.5.", font=font(18), fill="#9DA7B3")

    # 2x2 grid of repo cards
    for idx, (name, meta, desc) in enumerate(MODEL_CARDS):
        r, c = divmod(idx, 2)
        x1 = 296 + c * 476
        y1 = 248 + r * 206
        d.rounded_rectangle([x1, y1, x1 + 450, y1 + 178], 12, fill="#161B22", outline="#30363D", width=2)
        d.rounded_rectangle([x1 + 22, y1 + 20, x1 + 98, y1 + 46], 10, fill="#1F3B2D")
        d.text((x1 + 60, y1 + 33), "Model", font=font(14, bold=True), fill="#56D364", anchor="mm")
        d.text((x1 + 22, y1 + 62), name, font=font(24, bold=True), fill="#58A6FF")
        d.text((x1 + 22, y1 + 98), meta, font=font(15, mono=True), fill="#8B949E")
        draw_wrapped(d, (x1 + 22, y1 + 126), desc, font(16), "#C9D1D9", 406, line_gap=4)

    save_png("bench_desktop_model_listing.png", img)


def desktop_dark_checklist_essencia():
    w, h = DESKTOP
    img = Image.new("RGB", DESKTOP, "#12151B")
    d = ImageDraw.Draw(img)

    # IDE title bar
    d.rectangle([0, 0, w, 40], fill="#1A1F28")
    for i, color in enumerate(("#E56B6F", "#E9C46A", "#68B684")):
        cx = 22 + i * 22
        d.ellipse([cx - 6, 14, cx + 6, 26], fill=color)
    d.text((w // 2, 20), "essencia-mobile  —  release-checklist.md", font=font(15, bold=True, mono=True), fill="#E6EDF3", anchor="mm")
    d.line([(0, 40), (w, 40)], fill="#2F3746", width=1)

    # Left pane: Checklist
    d.text((40, 74), CHECKLIST_TITLE, font=font(24, bold=True), fill="#F5C400")
    d.text((40, 112), "Updated 10m ago  •  target: arm64-v8a release", font=font(15, mono=True), fill="#8B949E")
    y = 166
    for done, item in CHECKLIST_ITEMS:
        d.rounded_rectangle([40, y, 668, y + 104], 12, fill="#1A1F28", outline="#2F3746", width=2)
        d.rounded_rectangle([62, y + 32, 98, y + 68], 6, fill="#2EA043" if done else "#12151B", outline="#2EA043" if done else "#F5C400", width=3)
        if done:
            d.text((80, y + 50), "X", font=font(20, bold=True), fill="#FFFFFF", anchor="mm")
        draw_wrapped(d, (120, y + 26), item, font(20, bold=not done), "#E6EDF3" if not done else "#9DA7B3", 522, line_gap=6)
        y += 124

    # Right pane: Terminal
    d.rounded_rectangle([700, 74, w - 36, h - 36], 12, fill="#0A0C10", outline="#2F3746", width=2)
    d.rectangle([700, 74, w - 36, 116], fill="#1C212A")
    d.text((722, 95), "TERMINAL  —  cargo test & adb", font=font(15, bold=True, mono=True), fill="#8B949E", anchor="lm")
    term_lines = [
        ("$ cargo test -p essencia-inference", "#79C0FF"),
        ("running 79 tests", "#8B949E"),
        ("test pipeline::vision_gate ... ok", "#56D364"),
        ("test pipeline::ocr_seed_whisper ... ok", "#56D364"),
        ("test extraction::salvage_ws ... ok", "#56D364"),
        ("test extraction::strip_labels ... ok", "#56D364"),
        ("test result: ok. 79 passed; 0 failed", "#56D364"),
        ("", "#8B949E"),
        ("$ ./gradlew :app:testDebugUnitTest", "#79C0FF"),
        ("BUILD SUCCESSFUL in 30s", "#56D364"),
        ("", "#8B949E"),
        ("$ adb mdns services", "#79C0FF"),
        ("adb-00143154  192.168.0.164:39997", "#E6EDF3"),
    ]
    ty = 144
    for line, color in term_lines:
        if line:
            d.text((722, ty), line, font=font(16, mono=True), fill=color)
        ty += 34

    save_png("bench_desktop_dark_checklist_essencia.png", img)


def main():
    # Baseline (preserved verbatim)
    card("bench_lockscreen.png", "#101114", lockscreen)
    card("bench_todo_list.png", "#888880", todo_list)
    card("bench_cafe.png", "#14171C", cafe)
    # Hardened mobile vertical (720x1560)
    mobile_reddit_dense()
    mobile_news_headline()
    mobile_model_listing()
    mobile_dark_checklist_essencia()
    mobile_receipt_code()
    mobile_homescreen_widgets()
    mobile_lockscreen_notifs()
    mobile_chat_thread()
    # Hardened desktop landscape (1280x720)
    desktop_reddit_dense()
    desktop_news_headline()
    desktop_model_listing()
    desktop_dark_checklist_essencia()
    print("done")


if __name__ == "__main__":
    main()
