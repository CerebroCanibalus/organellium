# [DELTA] LUMINA 2.0 P6-quater (2026-11-18): EL ANALISIS DEL A/B EN UNA SESION.
#
# Lee las cuatro fotos de `luz_captura.ps1 -Escena sala-ab` y publica:
#   - la luma media de cada una (la escena entera),
#   - la luma media de la ZONA QUE CAMBIA (la mascara sale de ab3 contra ab1: la sombra del oclusor),
#   - el CONTROL: ab4 (se apago otra vez) contra ab1 (la referencia). Tiene que dar ~0; si no,
#     el instrumento no es atribuible y ninguna de las otras cifras vale.
#
# ASCII puro.
import sys
import numpy as np
from PIL import Image


def luma(path):
    a = np.asarray(Image.open(path).convert('RGB'), dtype=np.float32) / 255.0
    return a[:, :, 0] * 0.2126 + a[:, :, 1] * 0.7152 + a[:, :, 2] * 0.0722


def main(base):
    p = {}
    for tag in ('ab1-gi-off', 'ab2-gi1b', 'ab3-gi4b', 'ab4-control'):
        p[tag] = luma(base + '/' + tag + '.png')
    base_l = p['ab1-gi-off']
    mask = np.abs(p['ab3-gi4b'] - base_l) > 0.004
    ys, xs = np.nonzero(mask)
    print('escena: %d x %d ; zona que cambia (ab3 vs ab1): %.2f %% de los pixeles'
          % (base_l.shape[1], base_l.shape[0], 100.0 * mask.mean()))
    if len(ys):
        print('  caja: x %d..%d  y %d..%d' % (xs.min(), xs.max(), ys.min(), ys.max()))
    print()
    print('%-12s %-9s %-9s %-9s' % ('foto', 'luma', 'vs ab1', 'en la zona'))
    for tag in ('ab1-gi-off', 'ab2-gi1b', 'ab3-gi4b', 'ab4-control'):
        L = p[tag]
        zona = float(L[mask].mean()) if mask.any() else float('nan')
        print('%-12s %-9.5f %-9s %-9.5f'
              % (tag, L.mean(),
                 '-' if tag == 'ab1-gi-off' else '%+.2f %%' % (100.0 * (L.mean() - base_l.mean()) / base_l.mean()),
                 zona))
    print()
    d = np.abs(p['ab4-control'] - base_l)
    print('CONTROL (ab4 vs ab1): diff media=%.6f  p99=%.5f  >0.004=%.2f %%'
          % (d.mean(), np.percentile(d, 99), 100.0 * (d > 0.004).mean()))
    d2 = np.abs(p['ab2-gi1b'] - base_l)
    d3 = np.abs(p['ab3-gi4b'] - base_l)
    print('GI 1 bloque  vs off: diff media=%.6f  >0.004=%.2f %%' % (d2.mean(), 100.0 * (d2 > 0.004).mean()))
    print('GI 4 bloques vs off: diff media=%.6f  >0.004=%.2f %%' % (d3.mean(), 100.0 * (d3 > 0.004).mean()))
    print('GI 4 bloques vs 1:   diff media=%.6f  >0.004=%.2f %%'
          % (np.abs(p['ab3-gi4b'] - p['ab2-gi1b']).mean(),
             100.0 * (np.abs(p['ab3-gi4b'] - p['ab2-gi1b']) > 0.004).mean()))
    if mask.any():
        print()
        print('la sombra, foto a foto: off=%.4f  1b=%.4f (%+.1f %%)  4b=%.4f (%+.1f %%)'
              % (float(p['ab1-gi-off'][mask].mean()), float(p['ab2-gi1b'][mask].mean()),
                 100.0 * (p['ab2-gi1b'][mask].mean() - p['ab1-gi-off'][mask].mean()) / max(1e-9, p['ab1-gi-off'][mask].mean()),
                 float(p['ab3-gi4b'][mask].mean()),
                 100.0 * (p['ab3-gi4b'][mask].mean() - p['ab1-gi-off'][mask].mean()) / max(1e-9, p['ab1-gi-off'][mask].mean())))


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else '.')
