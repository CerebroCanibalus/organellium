# -*- coding: utf-8 -*-
"""Perfil de un CANAL de la captura a lo largo de la linea central (en bloques).

USO: python scripts/foto_canal_perfil.py <png> [--canal 0|1|2] [--bloques 20] [--ancho-bloque N]

POR QUE: `luz_perfil.py` da la LUMA por anillo; para leer un instrumento que codifica estados en los
canales (p.ej. `u_OrgField.w=4`: R = alfa del campo) hace falta el canal crudo y la distancia en
BLOQUES. El ancho de bloque se saca de la plataforma (61 bloques) si se pasa a mano, o se deduce de la
escala del mundo con `--ancho-bloque`.
"""
import sys

try:
    from PIL import Image
except ImportError:
    sys.exit('falta Pillow: pip install pillow')

ruta = sys.argv[1]
canal = 0
if '--canal' in sys.argv:
    canal = int(sys.argv[sys.argv.index('--canal') + 1])
pxPorBloque = None
if '--ancho-bloque' in sys.argv:
    pxPorBloque = float(sys.argv[sys.argv.index('--ancho-bloque') + 1])

im = Image.open(ruta).convert('RGB')
w, h = im.size
p = im.load()
cy = h // 2
cx = w // 2
if pxPorBloque is None:
    pxPorBloque = 8.0
print('imagen %dx%d  centro=(%d,%d)  px/bloque=%.2f  canal=%d' % (w, h, cx, cy, pxPorBloque, canal))
print('  bloques   valor   (rgb)')
paso = max(1, int(pxPorBloque))
for b in range(0, 26):
    x = cx + int(b * pxPorBloque)
    if x >= w:
        break
    rgb = p[x, cy]
    print('  %6.1f   %4d    %s' % (b, rgb[canal], rgb))
