# [DELTA] LUMINA 2.0 (2026-11-18): LA TABLA DE UNA TANDA DE FOTOS.
#
# Uso:  python scripts/foto_tabla.py <dir de PNG> <referencia sin .png> <nombre> [<nombre> ...]
#
# Para cada foto: luma media, cuanto sube respecto de la referencia, saturacion media (croma de camara) y
# cuantos pixeles cambian. Sirve para CUALQUIER escena y CUALQUIER perilla: es el mismo numero que se
# publica en el doc, sin volver a escribir el analisis cada vez.
#
# ASCII puro.
import sys
import numpy as np
from PIL import Image


def leer(ruta):
    a = np.asarray(Image.open(ruta).convert('RGB'), dtype=np.float32) / 255.0
    return a


def luma(a):
    return a[:, :, 0] * 0.2126 + a[:, :, 1] * 0.7152 + a[:, :, 2] * 0.0722


def croma(a):
    mx = a.max(axis=2)
    mn = a.min(axis=2)
    return float(np.mean((mx - mn) / np.maximum(mx, 1e-6)))


def main(base, ref, nombres):
    a0 = leer(base + '/' + ref + '.png')
    l0 = luma(a0)
    print('referencia: %-12s luma=%.5f  croma=%.4f' % (ref, l0.mean(), croma(a0)))
    print()
    print('%-12s %-9s %-10s %-9s %-9s' % ('foto', 'luma', 'vs ref', 'croma', 'cambia'))
    for n in nombres:
        a = leer(base + '/' + n + '.png')
        l = luma(a)
        d = np.abs(l - l0)
        print('%-12s %-9.5f %-10s %-9.4f %-9s'
              % (n, l.mean(),
                 '%+.2f %%' % (100.0 * (l.mean() - l0.mean()) / max(1e-9, l0.mean())),
                 croma(a),
                 '%.1f %%' % (100.0 * (d > 0.004).mean())))


if __name__ == '__main__':
    if len(sys.argv) < 4:
        print('uso: foto_tabla.py <dir> <ref> <nombre> [<nombre> ...]')
        sys.exit(2)
    main(sys.argv[1], sys.argv[2], sys.argv[3:])
