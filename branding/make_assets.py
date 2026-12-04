"""Genera íconos, logo del encabezado y banner de TV a partir de draw_icon.py.
Uso:  python branding/make_assets.py   (desde la raíz del proyecto)"""
import os, subprocess, sys, tempfile
from PIL import Image, ImageDraw, ImageFont

here = os.path.dirname(os.path.abspath(__file__))
res = os.path.join(here, "..", "app", "src", "main", "res")
tmp = tempfile.mkdtemp()
full_p, fg_p = os.path.join(tmp, "full.png"), os.path.join(tmp, "fg.png")
for p, mode in ((full_p, "full"), (fg_p, "fg")):
    subprocess.check_call([sys.executable, "-I", os.path.join(here, "draw_icon.py"), p, mode])
full, fg = Image.open(full_p).convert("RGBA"), Image.open(fg_p).convert("RGBA")
full.save(os.path.join(here, "icon.png"))

for d, k in {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}.items():
    folder = os.path.join(res, f"mipmap-{d}"); os.makedirs(folder, exist_ok=True)
    full.resize((int(48 * k),) * 2, Image.LANCZOS).save(os.path.join(folder, "ic_launcher.webp"), "WEBP", quality=92)
    c = Image.new("RGBA", (int(108 * k),) * 2, (0, 0, 0, 0))
    s = int(72 * k); c.paste(fg.resize((s, s), Image.LANCZOS), (int(18 * k),) * 2)
    c.save(os.path.join(folder, "ic_launcher_fg.webp"), "WEBP", quality=92)

os.makedirs(os.path.join(res, "drawable-nodpi"), exist_ok=True)
full.resize((192, 192), Image.LANCZOS).save(os.path.join(res, "drawable-nodpi", "logo.webp"), "WEBP", quality=92)

S = 4; W, H = 320 * S, 180 * S
b = Image.new("RGB", (W, H)); d = ImageDraw.Draw(b)
for y in range(H):
    t = y / H
    d.line([(0, y), (W, y)], fill=tuple(int(a + (c - a) * t) for a, c in zip((16, 30, 70), (8, 15, 38))))
L = 124 * S; ic = full.resize((L, L), Image.LANCZOS); b.paste(ic, (22 * S, 28 * S), ic)
f1 = ImageFont.truetype("C:/Windows/Fonts/segoeuib.ttf", 30 * S)
d.text((162 * S, 52 * S), "Descar", font=f1, fill=(255, 255, 255))
d.text((162 * S + d.textlength("Descar", font=f1), 52 * S), "gol", font=f1, fill=(61, 165, 255))
f2 = ImageFont.truetype("C:/Windows/Fonts/segoeui.ttf", 14 * S)
d.text((164 * S, 96 * S), "by TADevStudio", font=f2, fill=(120, 150, 215))
b.resize((320, 180), Image.LANCZOS).save(os.path.join(res, "drawable-xhdpi", "banner.png"), optimize=True)
print("assets ok")
