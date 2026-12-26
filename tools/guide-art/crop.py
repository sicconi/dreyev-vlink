"""Crops build/guide-art (GuideArtTest, 695 x 1000 px = 393 x 565 dp) into the app's pictures."""
from pathlib import Path
from PIL import Image

SRC, OUT = Path("app/build/guide-art"), Path("app/src/main/res/drawable-nodpi")
# Guide thumbnails (98 x 72 dp): left, top, width in px; the height follows.
THUMBS = {"drive": (36, 252, 306), "dynamics": (120, 185, 460), "tires": (24, 118, 270), "vehicle": (26, 720, 210), "map": (150, 640, 330), "camera": (30, 440, 620)}

for name in ("drive", "camera", "voice"):
    Image.open(SRC / f"{name}.png").convert("RGB").save(OUT / f"tour_{name}.webp", quality=88, method=6)
for name, (x, y, w) in THUMBS.items():
    box = (x, y, x + w, y + round(w * 72 / 98))
    Image.open(SRC / f"{name}.png").convert("RGB").crop(box).resize((294, 216), Image.LANCZOS).save(OUT / f"guide_{name}.webp", quality=88, method=6)
