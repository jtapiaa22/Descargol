import sys, math
from PIL import Image, ImageDraw, ImageFont
out, mode = sys.argv[1], sys.argv[2]   # mode: full | fg | glyph (sin fondo ni marca) | ball (solo la pelota)
S = 4; N = 1024 * S
BG_TOP, BG_BOT = (16, 30, 70), (8, 15, 38)
NAVY = (12, 24, 58); WHITE = (244, 247, 255)
BLUE = (61, 165, 255); BLUE2 = (47, 107, 255); MUTED = (100, 132, 205)

img = Image.new("RGBA", (N, N), (0, 0, 0, 0))
d = ImageDraw.Draw(img)
if mode == "full":
    bg = Image.new("RGBA", (N, N))
    bd = ImageDraw.Draw(bg)
    for y in range(N):
        t = y / N
        bd.line([(0, y), (N, y)], fill=tuple(int(a + (b - a) * t) for a, b in zip(BG_TOP, BG_BOT)) + (255,))
    m = Image.new("L", (N, N), 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, N - 1, N - 1], radius=int(N * 0.22), fill=255)
    img.paste(bg, (0, 0), m)

def P(x, y): return (x * S, y * S)

# líneas de movimiento (la pelota "cae")
for x, y0, y1 in ((440, 150, 200), (512, 118, 190), (584, 150, 200)):
    d.line([P(x, y0), P(x, y1)], fill=BLUE, width=26 * S)
    for yy in (y0, y1):
        r = 13 * S; d.ellipse([x * S - r, yy * S - r, x * S + r, yy * S + r], fill=BLUE)

# pelota
cx, cy, R = 512, 440, 205
ball = Image.new("RGBA", (N, N), (0, 0, 0, 0))
bd = ImageDraw.Draw(ball)
bd.ellipse([P(cx - R, cy - R), P(cx + R, cy + R)], fill=WHITE)
def pent(px, py, r, rot):
    return [P(px + r * math.cos(rot + k * 2 * math.pi / 5), py + r * math.sin(rot + k * 2 * math.pi / 5)) for k in range(5)]
rot = -math.pi / 2
pr = R * 0.30
bd.polygon(pent(cx, cy, pr, rot), fill=NAVY)
for k in range(5):
    a = rot + k * 2 * math.pi / 5
    # costura desde cada vértice del pentágono central hasta el borde
    bd.line([P(cx + pr * math.cos(a), cy + pr * math.sin(a)),
             P(cx + R * math.cos(a), cy + R * math.sin(a))], fill=NAVY, width=14 * S)
    # pentágonos del borde, entre costuras (se ven recortados)
    m = a + math.pi / 5
    bd.polygon(pent(cx + R * 0.97 * math.cos(m), cy + R * 0.97 * math.sin(m), R * 0.27, m + math.pi), fill=NAVY)
# recortar a la pelota y agregar borde
mask = Image.new("L", (N, N), 0)
ImageDraw.Draw(mask).ellipse([P(cx - R, cy - R), P(cx + R, cy + R)], fill=255)
img.paste(ball, (0, 0), mask)
d.ellipse([P(cx - R - 6, cy - R - 6), P(cx + R + 6, cy + R + 6)], outline=(150, 200, 255), width=8 * S)

# solo la pelota (puntero del navegador en TV): borde oscuro para que se vea sobre páginas blancas
if mode == "ball":
    b = Image.new("RGBA", (N, N), (0, 0, 0, 0))
    b.paste(ball, (0, 0), mask)
    bd2 = ImageDraw.Draw(b)
    bd2.ellipse([P(cx - R - 10, cy - R - 10), P(cx + R + 10, cy + R + 10)], outline=(150, 200, 255), width=10 * S)
    bd2.ellipse([P(cx - R - 22, cy - R - 22), P(cx + R + 22, cy + R + 22)], outline=NAVY, width=14 * S)
    e = R + 30
    b.crop((*P(cx - e, cy - e), *P(cx + e, cy + e))).resize((96, 96), Image.LANCZOS).save(out); print("ok", out); sys.exit(0)

# bandeja de descarga
w = 58 * S
x0, x1, ytop, ybot = 262, 762, 600, 728
pts = [P(x0, ytop), P(x0, ybot), P(x1, ybot), P(x1, ytop)]
d.line(pts, fill=BLUE, width=w, joint="curve")
for p in (pts[0], pts[3]):
    d.ellipse([p[0] - w / 2, p[1] - w / 2, p[0] + w / 2, p[1] + w / 2], fill=BLUE)

# marca de agua
if mode == "glyph":
    img.resize((1024, 1024), Image.LANCZOS).save(out); print("ok", out); sys.exit(0)
f = ImageFont.truetype("C:/Windows/Fonts/seguisb.ttf" if False else "C:/Windows/Fonts/segoeuib.ttf", 54 * S)
txt = "TADevStudio"
tw = d.textlength(txt, font=f)
d.text(((N - tw) / 2, 806 * S), txt, font=f, fill=MUTED)

img.resize((1024, 1024), Image.LANCZOS).save(out)
print("ok", out)
