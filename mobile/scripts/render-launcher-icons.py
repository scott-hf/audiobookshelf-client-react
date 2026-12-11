"""Render ShelfDroid's legacy launcher PNGs (and a preview) from the same geometry as
android/app/src/main/res/drawable-v24/ic_launcher_foreground.xml.

Android 8+ uses the adaptive vector icon; these PNG mipmaps only serve older launchers.
Usage: python mobile/scripts/render-launcher-icons.py [--preview out.png]
"""
import sys
from pathlib import Path

from PIL import Image, ImageDraw

NAVY = (15, 42, 63)
CREAM = (239, 232, 218)
AMBER = (244, 184, 96)
BLUE = (142, 195, 230)

RES = Path(__file__).resolve().parents[1] / "android/app/src/main/res"
SIZES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
SS = 8  # supersampling factor


def draw_artwork(d: ImageDraw.ImageDraw, s: float, ox: float = 0, oy: float = 0) -> None:
    """Draw the foreground in 108-unit adaptive-icon coordinates, scaled by s."""
    k, tx = 0.78, -1.6  # same group transform as the vector (pivot 54,54)
    P = lambda x, y: (ox + (54 + (x - 54) * k + tx) * s, oy + (54 + (y - 54) * k) * s)
    R = lambda x0, y0, x1, y1: [P(x0, y0), P(x1, y1)]
    d.rounded_rectangle(R(30.5, 40, 43.5, 74), radius=1.5 * k * s, fill=CREAM)
    d.rectangle(R(30.5, 45, 43.5, 47), fill=NAVY)
    d.rectangle(R(30.5, 65, 43.5, 67), fill=NAVY)
    d.rounded_rectangle(R(45.5, 31, 61.5, 74), radius=1.5 * k * s, fill=AMBER)
    d.polygon([P(50, 45.5), P(50, 58.5), P(59, 52)], fill=NAVY)
    d.polygon([P(62.2, 42.4), P(63.3, 40.6), P(72.9, 38.1), P(74.7, 39.2), P(83, 72), P(71.6, 72)], fill=BLUE)
    d.polygon([P(63.8, 46.6), P(76.4, 43.3), P(76.9, 45.2), P(64.3, 48.5)], fill=NAVY)
    d.rounded_rectangle(R(25.5, 72, 86.5, 77), radius=2 * k * s, fill=AMBER)


def render(px: int, round_mask: bool) -> Image.Image:
    big = px * SS
    img = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    # Legacy icons: the 108 canvas is cropped to its central 72 units, shown at full size.
    s = big / 72
    if round_mask:
        d.ellipse([0, 0, big - 1, big - 1], fill=NAVY)
    else:
        d.rounded_rectangle([0, 0, big - 1, big - 1], radius=big * 0.18, fill=NAVY)
    draw_artwork(d, s, ox=-18 * s, oy=-18 * s)
    if round_mask:
        mask = Image.new("L", (big, big), 0)
        ImageDraw.Draw(mask).ellipse([0, 0, big - 1, big - 1], fill=255)
        img.putalpha(Image.composite(img.getchannel("A"), mask, mask))
    return img.resize((px, px), Image.LANCZOS)


def main() -> None:
    for density, px in SIZES.items():
        render(px, False).save(RES / f"mipmap-{density}/ic_launcher.png")
        render(px, True).save(RES / f"mipmap-{density}/ic_launcher_round.png")
    if "--preview" in sys.argv:
        out = Path(sys.argv[sys.argv.index("--preview") + 1])
        sheet = Image.new("RGBA", (3 * 220, 220), (245, 245, 245, 255))
        sheet.alpha_composite(render(192, False), (14, 14))
        sheet.alpha_composite(render(192, True), (234, 14))
        small = render(48, False).resize((96, 96), Image.NEAREST)
        sheet.alpha_composite(small, (502, 62))
        sheet.save(out)


if __name__ == "__main__":
    main()
