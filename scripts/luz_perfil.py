# [DELTA] LUMINA 2.0 (2026-11-18) - EL PERFIL RADIAL DE UNA CAPTURA, SIN INTERPRETACION.
#
# POR QUE EXISTE: el juicio de un cambio de luz se hacia con el OJO y con numeros copiados a mano en
# cada corrida (max, p95, el perfil por anillos). Con esto, una captura y una referencia se comparan en
# un comando y el numero sale igual siempre.
#
# USO:
#   python scripts/luz_perfil.py build/shots/p1-ley/screenshots/shot.png
#   python scripts/luz_perfil.py build/shots/p1-ley/screenshots/shot.png --ref build/shots/p1-base/screenshots/shot.png
#   python scripts/luz_perfil.py <png> --giro           # perfil por SECTOR (mide si el charco es circulo)
#
# ASCII puro.

import argparse
import sys

try:
    from PIL import Image
except ImportError:
    sys.exit('falta Pillow: pip install pillow')

import numpy as np


def luma(png):
    a = np.asarray(Image.open(png).convert('RGB'), dtype=np.float32) / 255.0
    return a[:, :, 0] * 0.2126 + a[:, :, 1] * 0.7152 + a[:, :, 2] * 0.0722


def radial(x, ppb):
    h, w = x.shape
    cx, cy = w // 2, h // 2
    yy, xx = np.mgrid[0:h, 0:w]
    r = np.sqrt((xx - cx) ** 2 + (yy - cy) ** 2) / ppb
    filas = []
    for d in range(0, 16):
        m = (r >= d - 0.5) & (r < d + 0.5)
        if m.sum() == 0:
            break
        filas.append((d, float(x[m].mean()), int(m.sum())))
    return filas


def sectores(x, ppb, radio_bloques=5.0):
    """Luma media por SECTOR de 45 grados a `radio_bloques` del centro: un circulo da 8 iguales."""
    h, w = x.shape
    cx, cy = w // 2, h // 2
    yy, xx = np.mgrid[0:h, 0:w]
    dx = (xx - cx) / ppb
    dy = (yy - cy) / ppb
    r = np.sqrt(dx * dx + dy * dy)
    ang = (np.degrees(np.arctan2(dy, dx)) + 360.0) % 360.0
    m = r <= radio_bloques
    out = []
    for k in range(8):
        s = m & (ang >= k * 45.0) & (ang < (k + 1) * 45.0)
        out.append((k * 45, float(x[s].mean()) if s.sum() else 0.0))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('png')
    ap.add_argument('--ref', default=None, help='otra captura para comparar (vanilla o base)')
    ap.add_argument('--ppb', type=float, default=31.43, help='pixeles por bloque (calibrado del arnes)')
    ap.add_argument('--giro', action='store_true', help='perfil por SECTOR (circularidad)')
    args = ap.parse_args()

    a = luma(args.png)
    print('== ' + args.png)
    print('max=%.3f  p99=%.3f  p95=%.3f  media=%.3f  >0.90=%.2f%%  >0.99=%.2f%%'
          % (a.max(), np.percentile(a, 99), np.percentile(a, 95), a.mean(),
             100 * (a > 0.90).mean(), 100 * (a > 0.99).mean()))

    ra = radial(a, args.ppb)
    ref = None
    if args.ref:
        ref = luma(args.ref)
        rb = {d: v for (d, v, _n) in radial(ref, args.ppb)}
        print('\n== ' + args.ref)
        print('max=%.3f  p99=%.3f  p95=%.3f' % (ref.max(), np.percentile(ref, 99), np.percentile(ref, 95)))

    print('\nradio   nueva' + ('    ref     delta' if ref is not None else ''))
    for d, v, n in ra:
        if ref is not None:
            rv = rb.get(d, float('nan'))
            print('%2d bl   %.3f   %.3f   %+.3f' % (d, v, rv, v - rv))
        else:
            print('%2d bl   %.3f   (%d px)' % (d, v, n))

    if args.giro:
        print('\nsector   ' + str(args.png).split('/')[-2])
        ss = sectores(a, args.ppb)
        vals = [v for _k, v in ss]
        for k, v in ss:
            print('%3d-%-3d  %.3f' % (k, k + 45, v))
        if max(vals) > 1e-6:
            print('circularidad = min/max = %.3f  (1,000 = circulo perfecto; el diamante de vanilla'
                  ' por filas da esquinas bajas)' % (min(vals) / max(vals)))

    if ref is not None:
        d = np.abs(a - ref)
        print('\ndiff: media=%.4f  p99=%.4f  pixeles>0.05=%.2f%%'
              % (d.mean(), np.percentile(d, 99), 100 * (d > 0.05).mean()))


if __name__ == '__main__':
    main()
