#!/usr/bin/env python3
"""Side-by-side comparison of an app screenshot with its mockup render.

Usage: python3 -I scripts/compare.py <mockup.png> <screenshot.png> <out.png>

The mockup (1×, from design/maquette-png/) is scaled to the screenshot's width. The output shows, left to right: the
mockup, the screenshot, and a 50/50 blend of both, so offsets show as ghosts. Run from the repository root.
"""
import sys
from PIL import Image, ImageChops

def main():
    mock_path, shot_path, out_path = sys.argv[1:4]
    shot = Image.open(shot_path).convert("RGB")
    mock = Image.open(mock_path).convert("RGB")
    scale = shot.width / mock.width
    mock = mock.resize((shot.width, round(mock.height * scale)), Image.LANCZOS)
    h = max(mock.height, shot.height)
    def pad(im):
        c = Image.new("RGB", (im.width, h), (255, 0, 255))
        c.paste(im, (0, 0))
        return c
    mock, shot = pad(mock), pad(shot)
    blend = Image.blend(mock, shot, 0.5)
    out = Image.new("RGB", (shot.width * 3 + 32, h), (40, 40, 40))
    out.paste(mock, (0, 0))
    out.paste(shot, (shot.width + 16, 0))
    out.paste(blend, (2 * shot.width + 32, 0))
    out.save(out_path)
    diff = ImageChops.difference(mock, shot).convert("L")
    mean = sum(diff.tobytes()) / (diff.width * diff.height)
    print(f"mean abs difference: {mean:.1f} / 255")

if __name__ == "__main__":
    main()
