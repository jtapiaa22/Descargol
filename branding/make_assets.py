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

# --- banner de Android TV (en nodpi a 640x360: en equipos mdpi un banner xhdpi se achica a 160x90 y el launcher lo estira borroso): figura grande a la izquierda, nombre a la derecha
glyph_p = os.path.join(tmp, "glyph.png")
subprocess.check_call([sys.executable, "-I", os.path.join(here, "draw_icon.py"), glyph_p, "glyph"])
glyph = Image.open(glyph_p).convert("RGBA")
S = 4; W, H = 320 * S, 180 * S
b = Image.new("RGBA", (W, H)); d = ImageDraw.Draw(b)
for y in range(H):
    for x in range(0, W, 8):
        t = (x / W) * 0.5 + (y / H) * 0.5
        d.line([(x, y), (x + 7, y)], fill=tuple(int(a + (c - a) * t) for a, c in zip((18, 36, 84), (6, 12, 32))) + (255,))
g = glyph.crop(glyph.getbbox())                      # solo la pelota y la bandeja
gh = 128 * S; gw = int(g.width * gh / g.height)
b.alpha_composite(g.resize((gw, gh), Image.LANCZOS), (22 * S, (H - gh) // 2))
tx = 22 * S + gw + 14 * S; maxw = W - tx - 18 * S
size = 40
while True:
    f1 = ImageFont.truetype("C:/Windows/Fonts/segoeuib.ttf", size * S)
    if d.textlength("Descargol", font=f1) <= maxw or size <= 20: break
    size -= 1
f2 = ImageFont.truetype("C:/Windows/Fonts/segoeuisl.ttf" if os.path.exists("C:/Windows/Fonts/segoeuisl.ttf") else "C:/Windows/Fonts/segoeui.ttf", 15 * S)
ty = H // 2 - int(size * S * 0.78)
d.text((tx, ty), "Descar", font=f1, fill=(255, 255, 255))
d.text((tx + d.textlength("Descar", font=f1), ty), "gol", font=f1, fill=(61, 165, 255))
d.text((tx + 2 * S, ty + int(size * S * 1.25)), "by TADevStudio", font=f2, fill=(150, 175, 230))
b.convert("RGB").resize((640, 360), Image.LANCZOS).save(os.path.join(res, "drawable-nodpi", "banner.webp"), "WEBP", quality=92)
old = os.path.join(res, "drawable-xhdpi", "banner.png")
if os.path.exists(old): os.remove(old)

# --- puntero del navegador en TV
ball_p = os.path.join(tmp, "ball.png")
subprocess.check_call([sys.executable, "-I", os.path.join(here, "draw_icon.py"), ball_p, "ball"])
Image.open(ball_p).save(os.path.join(res, "drawable-nodpi", "cursor_ball.webp"), "WEBP", lossless=True)
print("assets ok")
