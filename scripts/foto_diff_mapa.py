# -*- coding: utf-8 -*-
"""Mapa de diferencias entre dos capturas (para VER donde cambia la luz).

USO: python scripts/foto_diff_mapa.py <nueva.png> <ref.png> [<salida.png>] [--amp 8]

Salida: la diferencia de LUMA, amplificada y en escala de grises (blanco = cambio grande), con el
centro marcado. Sirve para distinguir "el cambio es un halo alrededor del emisor" de "el cambio es un
rectangulo que no tiene nada que ver con la luz".
"""
import sys

try:
    from PIL import Image, ImageDraw
except ImportError:
    sys.exit('falta Pillow: pip install pillow')

nueva, ref = sys.argv[1], sys.argv[2]
salida = sys.argv[3] if len(sys.argv) > 3 and not sys.argv[3].startswith('--') else 'diff_mapa.png'
amp = 8.0
if '--amp' in sys.argv:
    amp = float(sys.argv[sys.argv.index('--amp') + 1])

a = Image.open(nueva).convert('RGB')
b = Image.open(ref).convert('RGB')
w, h = a.size
if b.size != a.size:
    b = b.resize(a.size)
pa, pb = a.load(), b.load()
out = Image.new('RGB', (w, h))
po = out.load()
mx = 0.0
for y in range(h):
    for x in range(w):
        la = 0.299 * pa[x, y][0] + 0.587 * pa[x, y][1] + 0.114 * pa[x, y][2]
        lb = 0.299 * pb[x, y][0] + 0.587 * pb[x, y][1] + 0.114 * pb[x, y][2]
        d = abs(la - lb)
        if d > mx:
            mx = d
        v = int(min(255, d * amp))
        po[x, y] = (v, v, v)
dib = ImageDraw.Draw(out)
dib.line([(w // 2 - 12, h // 2), (w // 2 + 12, h // 2)], fill=(255, 0, 0))
dib.line([(w // 2, h // 2 - 12), (w // 2, h // 2 + 12)], fill=(255, 0, 0))
out.save(salida)
print('max delta luma = %.3f (255 = %.3f)' % (mx, mx / 255.0))
print('guardado: ' + salida)
