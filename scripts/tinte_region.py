"""Mide el A/B del tinte del cristal sobre las fotos del banco (G15).

Uso: python scripts/tinte_region.py <dir-shots> [--pref on] [--ref off]

La escena `cristal` pone UNA pared de cristal AZUL partiendo una sala, con la fuente DETRAS y la
camara en LATERAL: la mitad inferior del encuadre es el lado que SOLO se ilumina cruzando el
cristal. Se compara la MEDIANA de esa banda entre el brazo con tinte y el brazo sin tinte, y se
publica la dominancia azul (B - (R+G)/2) y la luma.

Por que mediana y por que una banda: la foto tiene cielo, pared y suelo; el promedio de todo mezcla
el efecto con el terreno. Se usan varias BANDAS horizontales para ver si el efecto esta donde debe
(cerca del cristal) y no un cambio global. (o_-)
"""
import sys

from PIL import Image
import numpy as np

BANDAS = ((0, 270), (270, 540), (540, 810), (810, 1080))
X0, X1 = 200, 1720


def medir(ruta):
    a = np.asarray(Image.open(ruta).convert('RGB'), dtype=np.float32) / 255.0
    filas = []
    for y0, y1 in BANDAS:
        m = a[y0:y1, X0:X1].reshape(-1, 3)
        med = np.median(m, axis=0)
        luma = 0.2126 * med[0] + 0.7152 * med[1] + 0.0722 * med[2]
        dom_azul = med[2] - 0.5 * (med[0] + med[1])
        filas.append((med[0], med[1], med[2], luma, dom_azul))
    return a, filas


def main():
    d = sys.argv[1]
    on = sys.argv[2] if len(sys.argv) > 2 else 'cr2-on.png'
    off = sys.argv[3] if len(sys.argv) > 3 else 'cr1-off.png'
    a_on, f_on = medir(d + '/' + on)
    a_off, f_off = medir(d + '/' + off)
    print('%-12s %8s %8s %8s %8s | %8s' % ('banda', 'lumaOFF', 'lumaON', 'dLuma%', 'dAzul', 'cromaON'))
    for i, (y0, y1) in enumerate(BANDAS):
        lo = f_off[i]
        ln = f_on[i]
        dl = 100.0 * (ln[3] - lo[3]) / lo[3] if lo[3] else 0.0
        print('y%4d-%4d %8.4f %8.4f %+7.2f%% %+8.4f | %8.3f'
              % (y0, y1, lo[3], ln[3], dl, ln[4] - lo[4], ln[1]))
    dif = np.abs(a_on - a_off).mean(axis=2)
    print('\npixeles con |d| > 0,02: %.2f %%' % (100.0 * (dif > 0.02).mean()))
    ys, xs = np.where(dif > 0.02)
    if len(ys):
        print('  zona del cambio: y %d-%d  x %d-%d' % (ys.min(), ys.max(), xs.min(), xs.max()))


if __name__ == '__main__':
    main()
